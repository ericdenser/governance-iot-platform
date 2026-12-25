#!/usr/bin/env bash
# Rotates both Keycloak admins to random passwords and stores them with the other secrets (never printed):
#   master realm "admin" -> KEYCLOAK_ADMIN_PASSWORD; IOT-REALM "admin" (platform ROLE_ADMIN) -> IOT_ADMIN_PASSWORD.
# Logs in with the current master password (or the old default "admin").

set -euo pipefail

cd "$(dirname "$0")/.."
source scripts/load-env.sh

KC_CONTAINER="${KEYCLOAK_CONTAINER_NAME:-iot-keycloak}"
REALM="${KEYCLOAK_REALM:-IOT-REALM}"
KC_USER="${KEYCLOAK_ADMIN:-admin}"
CURRENT="${KEYCLOAK_ADMIN_PASSWORD:-admin}"
NEW_MASTER="$(python3 -I -c 'import secrets; print(secrets.token_urlsafe(24))')"
NEW_IOT="$(python3 -I -c 'import secrets; print(secrets.token_urlsafe(18))')"

kcadm() { docker exec "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh "$@"; }

# Keycloak may still be starting right after "up"; wait up to 2 min for the login to work
for i in $(seq 1 60); do
    kcadm config credentials --server "$KC_LOCAL" --realm master --user "$KC_USER" --password "$CURRENT" >/dev/null 2>&1 && break
    [ "$i" -eq 60 ] && { echo "Keycloak nao respondeu (ou KEYCLOAK_ADMIN_PASSWORD nao e a do admin do master)"; exit 1; }
    sleep 2
done

if [ -n "$(kcadm get users -r "$REALM" -q username=admin -q exact=true --fields id --format csv --noquotes)" ]; then
    kcadm set-password -r "$REALM" --username admin --new-password "$NEW_IOT"
    printf %s "$NEW_IOT" | scripts/secrets.sh set IOT_ADMIN_PASSWORD
    echo "OK admin da plataforma ($REALM) trocado; veja com scripts/secrets.sh get IOT_ADMIN_PASSWORD"
else
    printf %s "$NEW_IOT" | scripts/secrets.sh set IOT_ADMIN_PASSWORD
    echo "OK $REALM sem usuario admin; IOT_ADMIN_PASSWORD gravada para o proximo import"
fi

kcadm set-password -r master --username "$KC_USER" --new-password "$NEW_MASTER"
printf %s "$NEW_MASTER" | scripts/secrets.sh set KEYCLOAK_ADMIN_PASSWORD
echo "OK admin do Keycloak (master) trocado; veja com scripts/secrets.sh get KEYCLOAK_ADMIN_PASSWORD"
