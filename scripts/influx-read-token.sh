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

# id and token of our auth, only if it still reads the current bucket (a recreated bucket has a new id)
read -r auth_id token stale <<<"$(influx auth list --json | py "
d=[a for a in json.load(sys.stdin) if a.get('description')=='$DESC']
if not d: print('- - 0')
else:
    a=d[0]; ok=any('$bucket_id' in str(p) for p in a.get('permissions', []))
    print(a['id'], a['token'], 0 if ok else 1)")"

if [ "$auth_id" != "-" ] && [ "$stale" = "1" ]; then
  influx auth delete --id "$auth_id" >/dev/null
  echo "Token antigo apontava para outro bucket; removido." >&2
  token="-"
fi

if [ "$token" = "-" ]; then
  token="$(influx auth create --read-bucket "$bucket_id" --description "$DESC" --json | py "print(json.load(sys.stdin)['token'])")"
  echo "Token de leitura criado para o bucket $BUCKET." >&2
else
  echo "Token de leitura ja existia." >&2
fi

if [ "$(val INFLUX_READ_TOKEN)" = "$token" ]; then
  echo "INFLUX_READ_TOKEN no $ENV_FILE ja esta certo." >&2
  exit 0
fi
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
