#!/bin/sh



set -eu

TEMPLATE=/opt/keycloak/data/import/iot-realm.json.template
TARGET=/opt/keycloak/data/import/iot-realm.json

if [ -f "$TEMPLATE" ]; then
  echo "[import-entrypoint] Rendering $TEMPLATE -> $TARGET"
  sed \
    -e "s|\${GOVAPI_CLIENT_SECRET}|${GOVAPI_CLIENT_SECRET:-}|g" \
    -e "s|\${BFF_CLIENT_SECRET}|${BFF_CLIENT_SECRET:-}|g" \
    -e "s|\${AGENT_MQTT_CLIENT_SECRET}|${AGENT_MQTT_CLIENT_SECRET:-}|g" \
    -e "s|\${HOST_IP}|${HOST_IP:-localhost}|g" \
    -e "s|\${FRONTEND_URL}|${FRONTEND_URL}|g" \
    -e "s|\${BFF_PUBLIC_URL}|${BFF_PUBLIC_URL}|g" \
    -e "s|\${IOT_ADMIN_PASSWORD}|${IOT_ADMIN_PASSWORD:?IOT_ADMIN_PASSWORD obrigatoria}|g" \
    "$TEMPLATE" > "$TARGET"
fi

if [ -f "$TARGET" ]; then
  # --override false: so importa se o realm nao existir (preserva clients dos devices e usuarios)
  echo "[import-entrypoint] Importing realm (--override false)"
  # An existing realm is skipped without error, so a failure here means the realm is missing
  if ! /opt/keycloak/bin/kc.sh import --file "$TARGET" --override false; then
    echo "[import-entrypoint] Import do realm falhou (veja o erro acima; senha curta em IOT_ADMIN_PASSWORD?)"
    exit 1
  fi
fi

echo "[import-entrypoint] Starting Keycloak: $*"
exec /opt/keycloak/bin/kc.sh "$@"
