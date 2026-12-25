#!/usr/bin/env bash
# Hardens existing realms (the import template already has these): brute-force lockout, password policy,
# login/admin events, and no password login through IOT-REALM's public admin-cli. Idempotent.
# Follows the .env: second factor for administrators (ADMIN_SECOND_FACTOR) and Grafana's login (GRAFANA_PUBLIC_URL).

set -euo pipefail

cd "$(dirname "$0")/.."
source scripts/load-env.sh

KC_CONTAINER="${KEYCLOAK_CONTAINER_NAME:-iot-keycloak}"
REALM="${KEYCLOAK_REALM:-IOT-REALM}"
KC_USER="${KEYCLOAK_ADMIN:-admin}"
KC_PASS="${KEYCLOAK_ADMIN_PASSWORD:-admin}"

kcadm() { docker exec "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh "$@"; }

# Keycloak may still be starting right after "up"; wait up to 2 min for the login to work
for i in $(seq 1 60); do
    kcadm config credentials --server "$KC_LOCAL" --realm master --user "$KC_USER" --password "$KC_PASS" >/dev/null 2>&1 && break
    [ "$i" -eq 60 ] && { echo "Keycloak nao respondeu (ou KEYCLOAK_ADMIN_PASSWORD nao e a do admin do master)"; exit 1; }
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

# Second factor: a copy of the login flow that asks administrators for a code, and on the first time shows the QR code
FLOW=browser-admin-otp
current=$(kcadm get "realms/$REALM" --fields browserFlow --format csv --noquotes)
if [ "${ADMIN_SECOND_FACTOR:-false}" != true ]; then
    [ "$current" != "$FLOW" ] || kcadm update "realms/$REALM" -s browserFlow=browser
    echo "Segundo fator para administradores desligado (ADMIN_SECOND_FACTOR no .env)"
elif [ "$current" = "$FLOW" ]; then
    echo "OK segundo fator para administradores"
else
    execution() { kcadm get "authentication/flows/$1/executions" -r "$REALM" --fields id,displayName,providerId,requirement | python3 -I -c '
import sys, json
print([e["id"] for e in json.load(sys.stdin) if sys.argv[1] in (e.get("providerId"), e.get("displayName"))][-1])' "$2"; }
    require() { kcadm update "authentication/flows/$1/executions" -r "$REALM" -b "{\"id\":\"$2\",\"requirement\":\"$3\"}"; }
    # step <flow> <provider>: adds a required step and prints its id
    step() {
        kcadm create "authentication/flows/$1/executions/execution" -r "$REALM" -s provider="$2" >/dev/null 2>&1
        local id; id=$(execution "$1" "$2"); require "$1" "$id" REQUIRED; echo "$id"
    }
    is_admin() { kcadm create "authentication/executions/$1/config" -r "$REALM" -s alias="$2" \
        -s "config.condUserRole=$BFF.ROLE_ADMIN" -s "config.negate=$3" >/dev/null 2>&1; }

    # What an interrupted run left behind; the realm only starts to use the flow in the last line
    old=$(kcadm get authentication/flows -r "$REALM" --fields id,alias --format csv --noquotes | awk -F, -v f="$FLOW" '$2==f{print $1}')
    [ -z "$old" ] || kcadm delete "authentication/flows/$old" -r "$REALM"
    kcadm create authentication/flows/browser/copy -r "$REALM" -s newName="$FLOW" >/dev/null 2>&1
    # Whoever chose to have a second factor keeps being asked, administrators only by the step below
    is_admin "$(step "$FLOW%20Browser%20-%20Conditional%20OTP" conditional-user-role)" "$FLOW not admin" true
    kcadm create "authentication/flows/$FLOW%20forms/executions/flow" -r "$REALM" \
        -s alias="$FLOW-code" -s type=basic-flow -s provider=registration-page-form -s description="Second factor of the administrators" >/dev/null 2>&1
    require "$FLOW%20forms" "$(execution "$FLOW%20forms" "$FLOW-code")" CONDITIONAL
    is_admin "$(step "$FLOW-code" conditional-user-role)" "$FLOW admin" false
    step "$FLOW-code" auth-otp-form >/dev/null
    kcadm update "realms/$REALM" -s browserFlow="$FLOW"
    echo "OK segundo fator para administradores: o primeiro login de cada um mostra o QR code. Entre ja, antes de outra pessoa"
fi

# Grafana: a client that only returns to its address and only learns whether the person is an administrator
if [ -n "${GRAFANA_PUBLIC_URL:-}" ]; then
    grafana="${GRAFANA_PUBLIC_URL%/}"
    id=$(client_id grafana)
    if [ -z "$id" ]; then kcadm create clients -r "$REALM" -s clientId=grafana >/dev/null 2>&1; id=$(client_id grafana); fi
    # The secret goes in through stdin: arguments show in the list of processes
    python3 -I -c '
import json, os, sys
print(json.dumps({"name": "Grafana", "publicClient": False, "secret": os.environ["GRAFANA_CLIENT_SECRET"],
    "standardFlowEnabled": True, "directAccessGrantsEnabled": False, "serviceAccountsEnabled": False, "fullScopeAllowed": False,
    "redirectUris": [sys.argv[1] + "/login/generic_oauth"], "webOrigins": [],
    "attributes": {"pkce.code.challenge.method": "S256"}}))' "$grafana" \
        | docker exec -i "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh update "clients/$id" -r "$REALM" -f -
    if [ -z "$(kcadm get "clients/$id/protocol-mappers/models" -r "$REALM" --fields name --format csv --noquotes)" ]; then
        docker exec -i "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh create "clients/$id/protocol-mappers/models" -r "$REALM" -f - >/dev/null 2>&1 <<J
{"name":"roles","protocol":"openid-connect","protocolMapper":"oidc-usermodel-client-role-mapper","config":{
 "usermodel.clientRoleMapping.clientId":"$BFF","claim.name":"roles","multivalued":"true","jsonType.label":"String",
 "id.token.claim":"true","access.token.claim":"false","userinfo.token.claim":"true"}}
J
    fi
    allow grafana "$BFF" ROLE_ADMIN
    echo "OK login do Grafana pelo Keycloak, so para administradores: $grafana/"
fi
echo "Senhas atuais fora da politica continuam valendo ate a proxima troca."
