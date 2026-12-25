#!/usr/bin/env bash
# Forgets the second factor of one user (lost phone): the next login shows a new QR code. Usage: keycloak-reset-otp.sh <username>

set -euo pipefail

cd "$(dirname "$0")/.."
source scripts/load-env.sh

NAME="${1:-}"
[ -n "$NAME" ] || { echo "Uso: make keycloak-reset-otp USUARIO=admin"; exit 1; }
KC_CONTAINER="${KEYCLOAK_CONTAINER_NAME:-iot-keycloak}"
REALM="${KEYCLOAK_REALM:-IOT-REALM}"

kcadm() { docker exec "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh "$@"; }

kcadm config credentials --server "$KC_LOCAL" --realm master --user "${KEYCLOAK_ADMIN:-admin}" --password "$KEYCLOAK_ADMIN_PASSWORD" >/dev/null 2>&1 \
    || { echo "Keycloak nao respondeu (ou KEYCLOAK_ADMIN_PASSWORD nao e a do admin do master)"; exit 1; }
ID=$(kcadm get users -r "$REALM" -q username="$NAME" -q exact=true --fields id --format csv --noquotes)
[ -n "$ID" ] || { echo "Usuario $NAME nao existe no $REALM"; exit 1; }
removed=0
for c in $(kcadm get "users/$ID/credentials" -r "$REALM" --fields id,type --format csv --noquotes | awk -F, '$2=="otp"{print $1}'); do
    kcadm delete "users/$ID/credentials/$c" -r "$REALM"; removed=$((removed + 1))
done
if [ $removed -eq 0 ]; then echo "$NAME nao tinha segundo fator"; else echo "OK $NAME cadastra um novo segundo fator no proximo login"; fi
