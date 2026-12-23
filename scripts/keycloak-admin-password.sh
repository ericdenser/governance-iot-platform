#!/usr/bin/env bash
# Rotates both Keycloak admins to random passwords and stores them in .env (never printed):
#   master realm "admin" -> KEYCLOAK_ADMIN_PASSWORD; IOT-REALM "admin" (platform ROLE_ADMIN) -> IOT_ADMIN_PASSWORD.
# Logs in with the current master password (.env, or the old default "admin").

set -euo pipefail

cd "$(dirname "$0")/.."
set -a; source .env; set +a

KC_CONTAINER="${KEYCLOAK_CONTAINER_NAME:-iot-keycloak}"
REALM="${KEYCLOAK_REALM:-IOT-REALM}"
KC_USER="${KEYCLOAK_ADMIN:-admin}"
CURRENT="${KEYCLOAK_ADMIN_PASSWORD:-admin}"
NEW_MASTER="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
NEW_IOT="$(python3 -c 'import secrets; print(secrets.token_urlsafe(18))')"

kcadm() { docker exec "$KC_CONTAINER" /opt/keycloak/bin/kcadm.sh "$@"; }

# Writes KEY=value into .env, replacing the line if it exists
set_env() {
    python3 - "$1" "$2" <<'PY'
import re, sys
key, value = sys.argv[1], sys.argv[2]
p = ".env"; s = open(p).read()
if re.search(rf"(?m)^{key}=", s):
    s = re.sub(rf"(?m)^{key}=.*$", lambda m: f"{key}={value}", s)
else:
    s += ("" if s.endswith("\n") else "\n") + f"# make keycloak-admin-password\n{key}={value}\n"
open(p, "w").write(s)
PY
}

# Keycloak may still be starting right after "up"; wait up to 2 min for the login to work
for i in $(seq 1 60); do
    kcadm config credentials --server http://localhost:8080 --realm master --user "$KC_USER" --password "$CURRENT" >/dev/null 2>&1 && break
    [ "$i" -eq 60 ] && { echo "Keycloak nao respondeu (ou a senha do admin do master no .env esta errada)"; exit 1; }
    sleep 2
done

if [ -n "$(kcadm get users -r "$REALM" -q username=admin -q exact=true --fields id --format csv --noquotes)" ]; then
    kcadm set-password -r "$REALM" --username admin --new-password "$NEW_IOT"
    set_env IOT_ADMIN_PASSWORD "$NEW_IOT"
    echo "OK admin da plataforma ($REALM) trocado; nova senha em IOT_ADMIN_PASSWORD no .env"
else
    set_env IOT_ADMIN_PASSWORD "$NEW_IOT"
    echo "OK $REALM sem usuario admin; IOT_ADMIN_PASSWORD gravada para o proximo import"
fi

kcadm set-password -r master --username "$KC_USER" --new-password "$NEW_MASTER"
set_env KEYCLOAK_ADMIN_PASSWORD "$NEW_MASTER"
echo "OK admin do Keycloak (master) trocado; nova senha em KEYCLOAK_ADMIN_PASSWORD no .env"
