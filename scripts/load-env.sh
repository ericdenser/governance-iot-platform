# Sourced by the scripts of this folder: the .env plus the passwords, as variables of the script
# shellcheck shell=bash
set -a
# shellcheck disable=SC1091
source .env
for secret in "$(scripts/secrets.sh dir)"/*; do
  if [ -f "$secret" ]; then printf -v "$(basename "$secret")" %s "$(< "$secret")"; fi
done
unset secret
set +a
# Keycloak seen from inside its container; behind a proxy it answers on a sub-path
# shellcheck disable=SC2034
KC_LOCAL="${KEYCLOAK_RELATIVE_PATH:-}"; KC_LOCAL="http://localhost:8080${KC_LOCAL%/}"
