#!/usr/bin/env bash
# scripts/init_minio.sh against a throwaway MinIO: what the key of the services reaches, its change, and no password printed
set -euo pipefail
cd "$(dirname "$0")/../.."
eval "$(sed -n 's/^# \(M[A-Z]*_IMAGE=.*\)/export \1/p' .env.example)"
TMP=$(mktemp -d); C=minio-test-$$
trap 'docker rm -fv "$C" >/dev/null 2>&1 || true; rm -rf "$TMP"' EXIT
fails=0
ok() { if [ "$2" = "$3" ]; then echo "ok    $1"; else echo "FALHA $1: veio '$2', esperado '$3'"; fails=$((fails + 1)); fi; }

mkdir "$TMP/scripts"; cp scripts/init_minio.sh scripts/load-env.sh scripts/secrets.sh "$TMP/scripts/"
printf 'MINIO_ROOT_USER=admin\nMINIO_BUCKET=firmware-test\nMINIO_CONTAINER_NAME=%s\nMC_IMAGE=%s\n' "$C" "$MC_IMAGE" > "$TMP/.env"
S=$TMP/scripts/secrets.sh
unset SECRETS_DIR ENV_FILE
(cd "$TMP" && "$S" init >/dev/null)
get() { "$S" get "$1"; }
docker run -d --name "$C" --memory 512m -e MINIO_ROOT_USER=admin -e MINIO_ROOT_PASSWORD="$(get MINIO_ROOT_PASSWORD)" "$MINIO_IMAGE" server /data >/dev/null
for _ in $(seq 60); do ! docker exec "$C" curl -sf http://localhost:9000/minio/health/live >/dev/null || break; sleep 0.5; done

# as <key> <secret> <mc command>: yes when it works
as() {
  docker run --rm --network "container:$C" --entrypoint /bin/sh "$MC_IMAGE" -c \
    "mc alias set t http://localhost:9000 '$1' '$2' >/dev/null 2>&1; echo x > /tmp/f; $3" >/dev/null 2>&1 && echo sim || echo não
}
root() { as admin "$(get MINIO_ROOT_PASSWORD)" "$1"; }
init() { "$TMP/scripts/init_minio.sh" "$@" >> "$TMP/out" 2>&1 && echo sim || { tail -5 "$TMP/out" >&2; echo não; }; }

ok "cria o bucket e a chave" "$(init)" sim
key=$(get MINIO_ACCESS_KEY); secret=$(get MINIO_SECRET_KEY)
root 'mc mb t/other && mc cp /tmp/f t/other/f' >/dev/null
reach() {
  ok "$1: grava, lista, lê e apaga no bucket" "$(as "$key" "$secret" 'mc cp /tmp/f t/firmware-test/a/f && mc ls t/firmware-test/a/f && mc cat t/firmware-test/a/f && mc rm t/firmware-test/a/f')" sim
  ok "$1: não lê outro bucket" "$(as "$key" "$secret" 'mc cat t/other/f')" não
  ok "$1: não cria bucket" "$(as "$key" "$secret" 'mc mb t/another')" não
  ok "$1: não administra" "$(as "$key" "$secret" 'mc admin info t')" não
  ok "$1: não cria outra chave" "$(as "$key" "$secret" 'mc admin user svcacct add t admin')" não
}
reach "chave nova"

# The link of an OTA: signed by this key, it downloads and does nothing else
link=$(docker run --rm --network "container:$C" --entrypoint /bin/sh "$MC_IMAGE" -c \
  "mc alias set t http://localhost:9000 '$key' '$secret' >/dev/null; echo x > /tmp/f; mc cp /tmp/f t/firmware-test/ota.bin >/dev/null
   mc share download --json --expire 1h t/firmware-test/ota.bin" | python3 -I -c 'import json, sys; print(json.load(sys.stdin)["share"])')
answer() { docker exec "$C" curl -s -o /dev/null -w '%{http_code}' "$@"; }
ok "link de OTA baixa" "$(answer "$link")" 200
ok "link de OTA não envia" "$(answer -X PUT -d y "$link")" 403
ok "sem assinatura não baixa" "$(answer "${link%%\?*}")" 403

# An installation from before: the key had everything the root user has
root "mc admin user svcacct rm t $key && mc admin user svcacct add t admin --access-key $key --secret-key $secret" >/dev/null
ok "a chave antiga administrava" "$(as "$key" "$secret" 'mc admin info t')" sim
ok "rodar de novo restringe" "$(init)" sim
reach "chave antiga restringida"

root 'mc admin user svcacct add t admin --access-key somebodyelse --secret-key somebodyelse1' >/dev/null
ok "troca de chave" "$(init new-key)" sim
new=$(get MINIO_ACCESS_KEY); newsecret=$(get MINIO_SECRET_KEY)
ok "a chave gravada é outra" "$([ "$new" != "$key" ] && [ "$newsecret" != "$secret" ] && echo sim)" sim
ok "a nova funciona" "$(as "$new" "$newsecret" 'mc ls t/firmware-test')" sim
ok "a antiga vale até a limpeza" "$(as "$key" "$secret" 'mc ls t/firmware-test')" sim
ok "limpeza" "$(init prune)" sim
ok "a antiga deixa de valer" "$(as "$key" "$secret" 'mc ls t/firmware-test')" não
ok "a nova continua" "$(as "$new" "$newsecret" 'mc ls t/firmware-test')" sim
ok "chave de outra pessoa fica" "$(as somebodyelse somebodyelse1 'mc ls t')" sim

leaked=0
for value in "$key" "$secret" "$new" "$newsecret" "$(get MINIO_ROOT_PASSWORD)"; do ! grep -qF "$value" "$TMP/out" || leaked=$((leaked + 1)); done
ok "nenhuma chave aparece na saída" "$leaked" 0

if [ $fails -eq 0 ]; then echo "TUDO CERTO"; else echo "$fails falha(s)"; exit 1; fi
