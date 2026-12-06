#!/usr/bin/env bash
# Creates (once) the read-only InfluxDB token data-access uses and prints it for the .env
set -euo pipefail

ENV_FILE="${ENV_FILE:-.env}"
CONTAINER="${INFLUX_CONTAINER:-iot-influxdb}"
DESC="data-access read"

val() { grep -E "^$1=" "$ENV_FILE" | tail -1 | cut -d= -f2-; }
ADMIN_TOKEN="$(val INFLUX_TOKEN)"
ORG="$(val INFLUX_ORG)"; ORG="${ORG:-mackenzie}"
BUCKET="$(val INFLUX_BUCKET)"; BUCKET="${BUCKET:-telemetry_bucket}"
[ -n "$ADMIN_TOKEN" ] || { echo "INFLUX_TOKEN ausente em $ENV_FILE" >&2; exit 1; }

influx() { docker exec "$CONTAINER" influx "$@" --org "$ORG" --token "$ADMIN_TOKEN"; }
json_get() { python3 -I -c "import sys,json; $1"; }

existing="$(influx auth list --json | json_get "
d=json.load(sys.stdin)
print(next((a['token'] for a in d if a.get('description')=='$DESC'), ''))")"

if [ -z "$existing" ]; then
  bucket_id="$(influx bucket list --name "$BUCKET" --json | json_get "print(json.load(sys.stdin)[0]['id'])")"
  existing="$(influx auth create --read-bucket "$bucket_id" --description "$DESC" --json | json_get "print(json.load(sys.stdin)['token'])")"
  echo "Token de leitura criado para o bucket $BUCKET." >&2
else
  echo "Token de leitura ja existia." >&2
fi

echo "Cole no $ENV_FILE:" >&2
echo "INFLUX_READ_TOKEN=$existing"
