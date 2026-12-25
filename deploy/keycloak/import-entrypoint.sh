#!/bin/sh
# Reads the passwords from /run/secrets, imports the realm when it does not exist yet and starts Keycloak

set -eu

TEMPLATE=/opt/keycloak/data/import/iot-realm.json.template
# Inside the container: it holds the client secrets and the admin password
TARGET=/tmp/iot-realm.json

secret() { cat "/run/secrets/$1"; }
KC_DB_PASSWORD="$(secret POSTGRES_PASSWORD)"
KC_BOOTSTRAP_ADMIN_PASSWORD="$(secret KEYCLOAK_ADMIN_PASSWORD)"
export KC_DB_PASSWORD KC_BOOTSTRAP_ADMIN_PASSWORD
IOT_ADMIN_PASSWORD="$(secret IOT_ADMIN_PASSWORD)"

echo "[import-entrypoint] Rendering $TEMPLATE"
umask 077
sed \
  -e "s|\${GOVAPI_CLIENT_SECRET}|$(secret GOVAPI_CLIENT_SECRET)|g" \
  -e "s|\${BFF_CLIENT_SECRET}|$(secret BFF_CLIENT_SECRET)|g" \
  -e "s|\${AGENT_MQTT_CLIENT_SECRET}|$(secret AGENT_MQTT_CLIENT_SECRET)|g" \
  -e "s|\${HOST_IP}|${HOST_IP:-localhost}|g" \
  -e "s|\${FRONTEND_URL}|${FRONTEND_URL}|g" \
  -e "s|\${BFF_PUBLIC_URL}|${BFF_PUBLIC_URL}|g" \
  -e "s|\${IOT_ADMIN_PASSWORD}|${IOT_ADMIN_PASSWORD:?IOT_ADMIN_PASSWORD obrigatoria}|g" \
  "$TEMPLATE" > "$TARGET"

# --override false: so importa se o realm nao existir (preserva clients dos devices e usuarios)
echo "[import-entrypoint] Importing realm (--override false)"
# An existing realm is skipped without error, so a failure here means the realm is missing
if ! /opt/keycloak/bin/kc.sh import --file "$TARGET" --override false; then
  echo "[import-entrypoint] Import do realm falhou (veja o erro acima; senha curta em IOT_ADMIN_PASSWORD?)"
  exit 1
fi
rm -f "$TARGET"

echo "[import-entrypoint] Starting Keycloak: $*"
exec /opt/keycloak/bin/kc.sh "$@"
