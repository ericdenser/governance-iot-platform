#!/usr/bin/env bash
# Hardens existing realms (the import template already has these): brute-force lockout, password policy,
# login/admin events, and no password login through IOT-REALM's public admin-cli. Idempotent.

set -euo pipefail

cd "$(dirname "$0")/.."
set -a; source .env; set +a

KC_CONTAINER="${KEYCLOAK_CONTAINER_NAME:-iot-keycloak}"
REALM="${KEYCLOAK_REALM:-IOT-REALM}"
KC_USER="${KEYCLOAK_ADMIN:-admin}"
KC_PASS="${KEYCLOAK_ADMIN_PASSWORD:-admin}"

kcadm() { docker exec "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh "$@"; }

# Keycloak may still be starting right after "up"; wait up to 2 min for the login to work
for i in $(seq 1 60); do
    kcadm config credentials --server http://localhost:8080 --realm master --user "$KC_USER" --password "$KC_PASS" >/dev/null 2>&1 && break
    [ "$i" -eq 60 ] && { echo "Keycloak nao respondeu (ou a senha do admin do master no .env esta errada)"; exit 1; }
    sleep 2
done

# 5 wrong passwords lock the account for 1 min, growing to 15 min; never permanent (no lockout DoS)
for r in master "$REALM"; do
    kcadm update "realms/$r" \
        -s bruteForceProtected=true -s permanentLockout=false -s failureFactor=5 \
        -s waitIncrementSeconds=60 -s maxFailureWaitSeconds=900 -s minimumQuickLoginWaitSeconds=60 \
        -s 'passwordPolicy=length(10) and notUsername(undefined) and notEmail(undefined)' \
        -s eventsEnabled=true -s eventsExpiration=2592000 \
        -s adminEventsEnabled=true -s adminEventsDetailsEnabled=false
    echo "OK realm $r: bloqueio por forca bruta, politica de senha, eventos de login e admin"
done

# Public client accepting username+password is an unthrottled guessing endpoint; the platform never uses it
ADMIN_CLI_ID=$(kcadm get clients -r "$REALM" -q clientId=admin-cli --fields id --format csv --noquotes)
kcadm update "clients/$ADMIN_CLI_ID" -r "$REALM" -s directAccessGrantsEnabled=false
echo "OK $REALM/admin-cli sem login direto por senha"

# Keycloak 26.8.2+ only accepts Admin API tokens carrying the kc-admin-api audience
SCOPE_ID=$(kcadm get client-scopes -r "$REALM" --fields id,name --format csv --noquotes | awk -F, '$2=="kc-admin-api"{print $1}')
if [ -n "$SCOPE_ID" ]; then
    for c in "${GOVAPI_CLIENT_ID:-gov-api}" "${BFF_CLIENT_ID:-iot-bff}"; do
        CID=$(kcadm get clients -r "$REALM" -q clientId="$c" --fields id --format csv --noquotes)
        kcadm update "clients/$CID/default-client-scopes/$SCOPE_ID" -r "$REALM"
        echo "OK $REALM/$c com escopo kc-admin-api (Admin API)"
    done
fi
# Each client's token carries only the roles it uses. "Full scope allowed" is deprecated and logs a warning per token.
# The roles go in first, so no token is ever issued without them.
client_id() { kcadm get clients -r "$REALM" -q clientId="$1" --fields id --format csv --noquotes; }
# allow <client> <owner client of the roles, or "realm"> <role>...
allow() {
    local client=$1 owner=$2 path source body; shift 2
    if [ "$owner" = realm ]; then
        source="roles"; path="scope-mappings/realm"
    else
        source="clients/$(client_id "$owner")/roles"; path="scope-mappings/clients/$(client_id "$owner")"
    fi
    body=$(kcadm get "$source" -r "$REALM" --fields id,name | python3 -I -c '
import sys, json
print(json.dumps([r for r in json.load(sys.stdin) if r["name"] in sys.argv[1:]]))' "$@")
    docker exec -i "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh create "clients/$(client_id "$client")/$path" -r "$REALM" -f - <<<"$body" >/dev/null
}
GOV="${GOVAPI_CLIENT_ID:-gov-api}"; BFF="${BFF_CLIENT_ID:-iot-bff}"
allow "$BFF" realm ROLE_USER
allow "$BFF" realm-management manage-users view-users query-users
allow "$GOV" realm-management manage-clients manage-users view-realm
allow "$GOV" agent-mqtt GOV_API
for c in "$BFF" "$GOV" agent-mqtt; do
    kcadm update "clients/$(client_id "$c")" -r "$REALM" -s fullScopeAllowed=false
done
echo "OK $BFF, $GOV e agent-mqtt com token so com os papeis que usam"
echo "Senhas atuais fora da politica continuam valendo ate a proxima troca."
