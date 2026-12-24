#!/usr/bin/env bash
# Points the SPA/BFF login client of an existing realm to the addresses in .env (the realm is only imported once).
# Entries with another IP leave, any other entry stays. Idempotent.

set -euo pipefail

cd "$(dirname "$0")/.."
set -a; source .env; set +a

KC_CONTAINER="${KEYCLOAK_CONTAINER_NAME:-iot-keycloak}"
REALM="${KEYCLOAK_REALM:-IOT-REALM}"
KC_USER="${KEYCLOAK_ADMIN:-admin}"
KC_PASS="${KEYCLOAK_ADMIN_PASSWORD:-admin}"
KC_PATH="${KEYCLOAK_RELATIVE_PATH:-}"
CLIENT="${BFF_CLIENT_ID:-iot-bff}"
export BFF_PUBLIC_URL="${BFF_PUBLIC_URL:-http://${HOST_IP}:8083}" FRONTEND_URL="${FRONTEND_URL:-http://${HOST_IP}:5173}"

kcadm() { docker exec -i "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh "$@"; }

# Keycloak may still be starting right after "up"; wait up to 2 min for the login to work
for i in $(seq 1 60); do
    kcadm config credentials --server "http://localhost:8080${KC_PATH%/}" --realm master --user "$KC_USER" --password "$KC_PASS" >/dev/null 2>&1 </dev/null && break
    [ "$i" -eq 60 ] && { echo "Keycloak nao respondeu (ou a senha do admin do master no .env esta errada)"; exit 1; }
    sleep 2
done

ID=$(kcadm get clients -r "$REALM" -q clientId="$CLIENT" --fields id --format csv --noquotes </dev/null)
[ -n "$ID" ] || { echo "Client $CLIENT nao existe no realm $REALM"; exit 1; }

# The client JSON has the secret: it only goes through the pipe
updated=$(kcadm get "clients/$ID" -r "$REALM" </dev/null | python3 -I -c '
import json, os, re, sys
client = json.load(sys.stdin)
before = json.dumps(client, sort_keys=True)
bff, spa = (os.environ[k].rstrip("/") for k in ("BFF_PUBLIC_URL", "FRONTEND_URL"))
def other_ip(url):
    m = re.match(r"[a-z]+://((?:\d{1,3}\.){3}\d{1,3})(?=[:/]|$)", url)
    return bool(m) and not m.group(1).startswith("127.")
def merged(now, wanted):
    return wanted + [u for u in now if u not in wanted and not other_ip(u)]
client["rootUrl"] = client["adminUrl"] = bff
client["baseUrl"] = spa
client["redirectUris"] = merged(sorted(client.get("redirectUris", [])), [bff + "/*", spa + "/*"])
client["webOrigins"] = merged(sorted(client.get("webOrigins", [])), [bff, spa])
attributes = client.setdefault("attributes", {})
logout = [u for u in attributes.get("post.logout.redirect.uris", "").split("##") if u]
attributes["post.logout.redirect.uris"] = "##".join(merged(logout, [spa + "/*"]))
for key in ("redirectUris", "webOrigins"): client[key].sort()
before = json.loads(before)
for key in ("redirectUris", "webOrigins"): before[key] = sorted(before.get(key, []))
if before != client: print(json.dumps(client))
')

if [ -z "$updated" ]; then
    echo "OK $REALM/$CLIENT ja aceita ${FRONTEND_URL}"
else
    kcadm update "clients/$ID" -r "$REALM" -f - <<< "$updated"
    echo "OK $REALM/$CLIENT agora aceita ${FRONTEND_URL} e ${BFF_PUBLIC_URL}"
fi
