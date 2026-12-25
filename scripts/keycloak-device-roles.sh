#!/usr/bin/env bash
# Removes the realm default role (which grants ROLE_USER) from the service account of every device client,
# and "Full scope allowed", so a device token carries no role at all.
# Idempotent; users and other clients are not touched.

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

DEFAULT_ROLE="$(kcadm get "realms/$REALM" | python3 -I -c 'import sys,json; print(json.load(sys.stdin)["defaultRole"]["name"])')"

# Device clients are the ones whose clientId is the device UUID
DEVICES="$(kcadm get clients -r "$REALM" --fields id,clientId,serviceAccountsEnabled | python3 -I -c '
import sys, json, re
uuid = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
for c in json.load(sys.stdin):
    if c.get("serviceAccountsEnabled") and uuid.match(c.get("clientId", "")):
        print(c["clientId"] + "," + c["id"])')"

changed=0; total=0
for entry in $DEVICES; do
    client="${entry%,*}"
    total=$((total + 1))
    account="service-account-${client}"
    roles="$(kcadm get-roles -r "$REALM" --uusername "$account" || true)"
    if grep -q "\"name\" : \"$DEFAULT_ROLE\"" <<<"$roles"; then
        kcadm remove-roles -r "$REALM" --uusername "$account" --rolename "$DEFAULT_ROLE"
        changed=$((changed + 1))
    fi
    kcadm update "clients/${entry#*,}" -r "$REALM" -s fullScopeAllowed=false
done
echo "OK $total device(s); default role ($DEFAULT_ROLE) removed from $changed"
