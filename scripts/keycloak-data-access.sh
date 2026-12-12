#!/usr/bin/env bash
# Prepares an existing realm for data clients: ROLE_DATA_READER and the gov-api rights to set it up.
# Idempotent; only adds, never overwrites what the realm already has.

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

if kcadm get "roles/ROLE_DATA_READER" -r "$REALM" >/dev/null 2>&1; then
    echo "OK role ROLE_DATA_READER ja existe"
else
    kcadm create roles -r "$REALM" -s name=ROLE_DATA_READER \
        -s 'description=Read-only access to device data through data-access' >/dev/null
    echo "Criada role ROLE_DATA_READER"
fi

# add-roles ignores roles the account already has
kcadm add-roles -r "$REALM" --uusername service-account-gov-api --cclientid realm-management \
    --rolename manage-users --rolename view-realm
echo "OK service-account-gov-api com manage-users e view-realm"
