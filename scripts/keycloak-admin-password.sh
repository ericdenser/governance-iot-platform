#!/usr/bin/env bash
# Rotates the Keycloak master admin password: logs in with the current one (.env, or the old default "admin"),
# sets a random one and stores it in .env as KEYCLOAK_ADMIN_PASSWORD. The password is never printed.

set -euo pipefail

cd "$(dirname "$0")/.."
set -a; source .env; set +a

KC_CONTAINER="${KEYCLOAK_CONTAINER_NAME:-iot-keycloak}"
KC_USER="${KEYCLOAK_ADMIN:-admin}"
CURRENT="${KEYCLOAK_ADMIN_PASSWORD:-admin}"
NEW="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"

kcadm() { docker exec "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh "$@"; }

kcadm config credentials --server http://localhost:8080 --realm master --user "$KC_USER" --password "$CURRENT" >/dev/null
kcadm set-password -r master --username "$KC_USER" --new-password "$NEW"

if grep -qE '^KEYCLOAK_ADMIN_PASSWORD=' .env; then
    python3 - "$NEW" <<'PY'
import re, sys
p = ".env"; s = open(p).read()
s = re.sub(r"(?m)^KEYCLOAK_ADMIN_PASSWORD=.*$", "KEYCLOAK_ADMIN_PASSWORD=" + sys.argv[1], s)
open(p, "w").write(s)
PY
else
    printf '\n# Keycloak master admin (make keycloak-admin-password)\nKEYCLOAK_ADMIN_PASSWORD=%s\n' "$NEW" >> .env
fi
echo "OK senha do admin do Keycloak trocada e gravada no .env (KEYCLOAK_ADMIN_PASSWORD)"
