#!/usr/bin/env bash
# Creates (once) the read-only InfluxDB token data-access uses and writes it to the .env
set -euo pipefail

ENV_FILE="${ENV_FILE:-.env}"
CONTAINER="${INFLUX_CONTAINER:-iot-influxdb}"
DESC="data-access read"

# A missing key is empty, not an error; surrounding quotes are dropped
val() { { grep -E "^$1=" "$ENV_FILE" || true; } | tail -1 | cut -d= -f2- | sed -e 's/^"\(.*\)"$/\1/' -e "s/^'\(.*\)'$/\1/"; }
ADMIN_TOKEN="$(val INFLUX_TOKEN)"
ORG="$(val INFLUX_ORG)"; ORG="${ORG:-mackenzie}"
BUCKET="$(val INFLUX_BUCKET)"; BUCKET="${BUCKET:-telemetry_bucket}"
[ -n "$ADMIN_TOKEN" ] || { echo "INFLUX_TOKEN ausente em $ENV_FILE" >&2; exit 1; }

influx() { docker exec "$CONTAINER" influx "$@" --org "$ORG" --token "$ADMIN_TOKEN"; }
py() { python3 -I -c "import sys,json; $1"; }

bucket_id="$(influx bucket list --name "$BUCKET" --json | py "print(json.load(sys.stdin)[0]['id'])")"

# InfluxDB 2.10 keeps only the hash of a token, so the one in the .env cannot be looked up: it is tried instead
current="$(val INFLUX_READ_TOKEN)"
if [ -n "$current" ] && [ "$current" != "$ADMIN_TOKEN" ] \
  && docker exec "$CONTAINER" influx bucket list --id "$bucket_id" --org "$ORG" --token "$current" >/dev/null 2>&1; then
  echo "INFLUX_READ_TOKEN no $ENV_FILE ja esta certo." >&2
  exit 0
fi

# The old ones are of no use to anyone: nobody can read them back
for id in $(influx auth list --json | py "[print(a['id']) for a in json.load(sys.stdin) if a.get('description')=='$DESC']"); do
  # This command is the one that takes no --org
  docker exec "$CONTAINER" influx auth delete --id "$id" --token "$ADMIN_TOKEN" >/dev/null
  echo "Token de leitura antigo removido." >&2
done
token="$(influx auth create --read-bucket "$bucket_id" --description "$DESC" --json | py "print(json.load(sys.stdin)['token'])")"
[ -n "$token" ] || { echo "O InfluxDB nao devolveu o token criado." >&2; exit 1; }
echo "Token de leitura criado para o bucket $BUCKET." >&2

python3 -I - "$ENV_FILE" "$token" <<'PYW'
import re, sys
p, token = sys.argv[1], sys.argv[2]
s = open(p).read()
if re.search(r"(?m)^INFLUX_READ_TOKEN=", s):
    s = re.sub(r"(?m)^INFLUX_READ_TOKEN=.*$", lambda m: "INFLUX_READ_TOKEN=" + token, s)
else:
    s += ("" if s.endswith("\n") else "\n") + "INFLUX_READ_TOKEN=" + token + "\n"
open(p, "w").write(s)
PYW
echo "INFLUX_READ_TOKEN gravado no $ENV_FILE." >&2
# exit 3 tells the Makefile the token changed and data-access must be recreated
exit 3
