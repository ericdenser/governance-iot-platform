#!/usr/bin/env bash
# Passwords and keys of the stack, one file each in SECRETS_DIR; compose hands every service only the ones it uses.
# Usage: secrets.sh init | check | get <name> | set <name> (value on stdin) | names | dir
set -euo pipefail
cd "$(dirname "$0")/.."

ENV_FILE="${ENV_FILE:-.env}"
# Filled with random values by init
GENERATED=(POSTGRES_PASSWORD REDIS_SESSION_PASSWORD REDIS_STREAMS_PASSWORD INFLUX_PASSWORD INFLUX_TOKEN
  GOVAPI_CLIENT_SECRET BFF_CLIENT_SECRET AGENT_MQTT_CLIENT_SECRET
  MINIO_ROOT_PASSWORD MINIO_ACCESS_KEY MINIO_SECRET_KEY BACKUP_PASSWORD GRAFANA_ADMIN_PASSWORD)
# Typed by people, so chosen by them or by make setup
ADMINS=(KEYCLOAK_ADMIN_PASSWORD IOT_ADMIN_PASSWORD)
# Empty until something fills them; the two proxies carry a password in the address
OPTIONAL=(INFLUX_READ_TOKEN ALERT_TELEGRAM_BOT_TOKEN ALERT_HTTPS_PROXY
  BACKUP_REMOTE_ACCESS_KEY BACKUP_REMOTE_SECRET_KEY BACKUP_HTTPS_PROXY)
NAMES=("${GENERATED[@]}" "${ADMINS[@]}" "${OPTIONAL[@]}")

fail() { echo "ERRO: $*" >&2; exit 1; }
# Last value of a line of the .env, without the quotes around it
from_env() {
  { grep -E "^$1=" "$ENV_FILE" 2>/dev/null || true; } | tail -1 | cut -d= -f2- | tr -d '\r' \
    | sed -e 's/^"\(.*\)"$/\1/' -e "s/^'\(.*\)'$/\1/"
}
DIR="${SECRETS_DIR:-$(from_env SECRETS_DIR)}"
DIR="${DIR:-$PWD/secrets}"
[[ "$DIR" = /* ]] || fail "SECRETS_DIR precisa ser um caminho completo, começando com /"

known() { [[ " ${NAMES[*]} " == *" $1 "* ]] || fail "segredo desconhecido: $1"; }
get() { if [ -e "$DIR/$1" ]; then cat "$DIR/$1"; fi; }
# Services run with different users and all must read their file: the closed folder is what keeps other people out.
# Written in place, because a running container keeps seeing the same file
put() {
  mkdir -p "$DIR"; chmod 700 "$DIR"
  printf %s "$2" > "$DIR/$1"; chmod 644 "$DIR/$1"
  # Run by root, the backup container still reads the folder as uid 1000
  if [ "$(id -u)" -eq 0 ]; then chown 1000 "$DIR" "$DIR/$1"; fi
}

# What an older .env still holds comes first: a new random password would not open the databases that already exist
move_from_env() {
  local n value current moved=0
  for n in "${NAMES[@]}"; do
    grep -qE "^$n=" "$ENV_FILE" || continue
    value=$(from_env "$n"); current=$(get "$n")
    if [ -n "$value" ] && [[ "$value" != changeme* ]]; then
      if [ -n "$current" ] && [ "$current" != "$value" ]; then
        fail "$n tem um valor no $ENV_FILE e outro em $DIR/$n. Apague a linha do $ENV_FILE se o arquivo é o certo."
      fi
      put "$n" "$value"
      [ "$(get "$n")" = "$value" ] || fail "$n não foi gravado; o $ENV_FILE ficou como estava"
      moved=$((moved + 1))
    fi
    sed -i "/^$n=/d" "$ENV_FILE"
  done
  if [ $moved -gt 0 ]; then echo "$moved senhas saíram do $ENV_FILE para $DIR"; fi
}

init() {
  [ -f "$ENV_FILE" ] || fail "$ENV_FILE não encontrado. Rode cp .env.example .env antes."
  move_from_env
  # Until 2026-12-25 Keycloak left the realm with every password in clear here; now it stays inside the container
  rm -f deploy/keycloak/iot-realm.json
  local n
  for n in "${GENERATED[@]}"; do
    [ -z "$(get "$n")" ] || continue
    # Hex only: the realm is rendered with sed. MinIO takes 3-20 characters in the access key and 8-40 in the secret
    case $n in
      MINIO_ACCESS_KEY) put "$n" "gov$(openssl rand -hex 8)" ;;
      MINIO_*) put "$n" "$(openssl rand -hex 16)" ;;
      *) put "$n" "$(openssl rand -hex 24)" ;;
    esac
    echo "$n gerado"
    [ "$n" != BACKUP_PASSWORD ] || echo "IMPORTANTE: guarde $DIR/BACKUP_PASSWORD também fora desta máquina; sem ela o backup não abre."
  done
  # Compose refuses to start a service whose file does not exist
  for n in "${ADMINS[@]}" "${OPTIONAL[@]}"; do [ -e "$DIR/$n" ] || put "$n" ""; done
  chmod 700 "$DIR"
}

check() {
  local n value
  for n in "${NAMES[@]}"; do
    if grep -qE "^$n=..*" "$ENV_FILE"; then fail "$n ainda está no $ENV_FILE. As senhas agora ficam em $DIR: rode make init-secrets, que leva os valores."; fi
    [ -e "$DIR/$n" ] || fail "falta $DIR/$n. Rode make init-secrets (só preenche o que falta)."
  done
  for n in "${GENERATED[@]}"; do [ -n "$(get "$n")" ] || fail "$DIR/$n está vazio. Rode make init-secrets."; done
  # The realm password policy: with a shorter one the import of the realm fails
  for n in "${ADMINS[@]}"; do
    value=$(get "$n")
    [ ${#value} -ge 10 ] || fail "$n precisa de 10 ou mais caracteres. Grave com: printf %s 'a senha' > $DIR/$n"
  done
}

case "${1:-}" in
  init|check) "$1" ;;
  get) known "${2:-}"; get "$2" ;;
  set) known "${2:-}"; put "$2" "$(cat)" ;;
  names) printf '%s\n' "${NAMES[@]}" ;;
  dir) echo "$DIR" ;;
  *) fail "uso: secrets.sh init | check | get <nome> | set <nome> | names | dir" ;;
esac
