#!/usr/bin/env bash
# scripts/secrets.sh on throwaway folders: nothing here touches the real .env
set -euo pipefail
cd "$(dirname "$0")/../.."
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
export ENV_FILE=$TMP/env SECRETS_DIR=$TMP/secrets
fails=0
S=scripts/secrets.sh
ok() { if [ "$2" = "$3" ]; then echo "ok    $1"; else echo "FALHA $1: veio '$2', esperado '$3'"; fails=$((fails + 1)); fi; }
refuse() { local what=$1 text=$2; shift 2; if "$@" >"$TMP/out" 2>&1; then echo "FALHA $what (deveria recusar)"; fails=$((fails + 1)); elif grep -q "$text" "$TMP/out"; then echo "ok    $what"; else echo "FALHA $what: $(cat "$TMP/out")"; fails=$((fails + 1)); fi; }
sum() { (cd "$SECRETS_DIR" && sha256sum ./* | sha256sum); }

cp .env.example "$ENV_FILE"
refuse "sem os arquivos não sobe" "make init-secrets" $S check
$S init >/dev/null
refuse "senha de administrador é de quem instala" "10 ou mais" $S check
printf 'curta' | $S set IOT_ADMIN_PASSWORD; printf 'senha-longa-1' | $S set KEYCLOAK_ADMIN_PASSWORD
refuse "senha curta é recusada" "IOT_ADMIN_PASSWORD precisa" $S check
printf 'senha-longa-2' | $S set IOT_ADMIN_PASSWORD
ok "instalação nova fica pronta" "$($S check && echo sim)" sim
ok "um arquivo por segredo" "$(ls "$SECRETS_DIR" | sort | xargs)" "$($S names | sort | xargs)"
ok "a pasta é fechada" "$(stat -c %a "$SECRETS_DIR")" 700
ok "os serviços leem o arquivo" "$(stat -c %a "$SECRETS_DIR/POSTGRES_PASSWORD")" 644
ok "limite da chave do MinIO" "$([ "$($S get MINIO_ACCESS_KEY | wc -c)" -le 20 ] && echo sim)" sim
before=$(sum); $S init >/dev/null
ok "rodar de novo não muda nada" "$(sum)" "$before"
inode=$(stat -c %i "$SECRETS_DIR/INFLUX_READ_TOKEN"); printf 'novo' | $S set INFLUX_READ_TOKEN
ok "trocar mantém o mesmo arquivo" "$(stat -c %i "$SECRETS_DIR/INFLUX_READ_TOKEN")" "$inode"

# An installation from before: everything in the .env
rm -rf "$SECRETS_DIR"
cat > "$ENV_FILE" <<'OLD'
HOST_IP=10.0.0.5
POSTGRES_USER=admin
POSTGRES_PASSWORD=velha-do-banco
INFLUX_TOKEN="com=igual&aspas=="
MINIO_ROOT_PASSWORD='simples'
GOVAPI_CLIENT_SECRET=changeme
IOT_ADMIN_PASSWORD=senha com $cifrao e #
KEYCLOAK_ADMIN_PASSWORD=velha-do-master
OUTBOUND_PROXY=http://u:p@proxy:8080
INFLUX_READ_TOKEN=
MQTT_JWT_REFRESH_MARGIN_S=90
OLD
refuse "senha no .env para o make up" "ainda está no" $S check
$S init >/dev/null
ok "senha do banco é a mesma" "$($S get POSTGRES_PASSWORD)" velha-do-banco
ok "aspas saem, o resto fica" "$($S get INFLUX_TOKEN)" 'com=igual&aspas=='
ok "aspas simples" "$($S get MINIO_ROOT_PASSWORD)" simples
ok "espaço, cifrão e cerquilha" "$($S get IOT_ADMIN_PASSWORD)" 'senha com $cifrao e #'
ok "proxy com senha" "$($S get OUTBOUND_PROXY)" http://u:p@proxy:8080
ok "changeme vira senha de verdade" "$($S get GOVAPI_CLIENT_SECRET | wc -c)" 48
ok "no .env fica só o que não é segredo" "$(xargs < "$ENV_FILE")" "HOST_IP=10.0.0.5 POSTGRES_USER=admin MQTT_JWT_REFRESH_MARGIN_S=90"
ok "e a stack pode subir" "$($S check && echo sim)" sim

echo "POSTGRES_PASSWORD=outra" >> "$ENV_FILE"
refuse "dois valores diferentes: não escolhe sozinho" "um valor no" $S init
ok "e não muda nenhum dos dois" "$($S get POSTGRES_PASSWORD) $(grep -c outra "$ENV_FILE")" "velha-do-banco 1"
refuse "nome errado" "desconhecido" $S get POSTGRES_PASWORD
SECRETS_DIR=relativo refuse "caminho incompleto" "caminho completo" $S dir
# make setup fills HOST_IP only when nobody chose one. The fake docker stops it right after that
mkdir -p "$TMP/copy" "$TMP/bin"; cp -R Makefile scripts "$TMP/copy/"; printf '#!/bin/sh\nexit 1\n' > "$TMP/bin/docker"; chmod +x "$TMP/bin/docker"
address() {
  { cat .env.example; [ -z "$1" ] || echo "HOST_IP=$1"; } > "$TMP/copy/.env"
  env -u ENV_FILE -u SECRETS_DIR PATH="$TMP/bin:$PATH" make -C "$TMP/copy" setup >/dev/null 2>&1 || true
  grep '^HOST_IP=' "$TMP/copy/.env" | tail -1 | cut -d= -f2
}
ok "setup mantém o endereço posto no fim do .env" "$(address iot.example.com)" iot.example.com
ok "setup preenche o endereço que falta" "$(address "")" "$(hostname -I | awk '{print $1}')"


[ $fails -eq 0 ] && echo "TUDO CERTO" || { echo "$fails falha(s)"; exit 1; }
