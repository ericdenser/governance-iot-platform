#!/usr/bin/env bash
# Backs up, destroys and restores a small stack of its own (containers sbt-*, nothing published). Needs only docker.
set -euo pipefail
cd "$(dirname "$0")/.."

MINIO_IMAGE="${MINIO_IMAGE:-minio/minio:RELEASE.2025-09-07T16-13-09Z-cpuv1}"
IMAGE=stack-backup-test NET=sbt-net DIR=$(mktemp -d)
TOKEN=test-operator-token
fails=0

cleanup() {
  docker rm -fv sbt-pg sbt-minio sbt-influx sbt-backup >/dev/null 2>&1 || true
  docker volume rm sbt-work >/dev/null 2>&1 || true
  docker network rm $NET >/dev/null 2>&1 || true
  rm -rf "$DIR"
}
trap cleanup EXIT
ok() { echo "ok    $1"; }
bad() { echo "FALHA $1"; fails=$((fails + 1)); }
expect() { local what=$1; shift; if "$@" >"$DIR/out" 2>&1; then ok "$what"; else bad "$what"; tail -5 "$DIR/out"; fi; }
refuse() { local what=$1 text=$2; shift 2; if "$@" >"$DIR/out" 2>&1; then bad "$what (deveria falhar)"; elif grep -q "$text" "$DIR/out"; then ok "$what"; else bad "$what"; tail -5 "$DIR/out"; fi; }

pg() { docker exec sbt-pg psql -qXAt -U admin -d "$1" -c "$2"; }
flux() { docker exec sbt-influx influx "$@" --org o --token $TOKEN; }
rcl() { docker exec sbt-backup sh -c "RCLONE_CONFIG=/dev/null RCLONE_CONFIG_M_TYPE=s3 RCLONE_CONFIG_M_PROVIDER=Minio RCLONE_CONFIG_M_ENDPOINT=http://sbt-minio:9000 RCLONE_CONFIG_M_ACCESS_KEY_ID=admin RCLONE_CONFIG_M_SECRET_ACCESS_KEY=password1 rclone $1"; }
sb() { docker exec sbt-backup stack-backup "$@"; }
# to <bucket> <command>: the same, with that bucket as the remote and a lock of 60 days required
to() { docker exec -e BACKUP_REMOTE_REPOSITORY="s3:http://sbt-minio:9000/$1/stack" -e BACKUP_REMOTE_LOCK_DAYS=60 sbt-backup stack-backup "$2"; }
secret() { printf %s "$2" > "$DIR/secrets/$1"; }
# start <password>: the container idles, each command is run by the test
start() {
  docker rm -f sbt-backup >/dev/null 2>&1 || true
  secret BACKUP_PASSWORD "$1"
  docker run -d --init --name sbt-backup --user "$(id -u):$(id -g)" --network $NET --read-only --tmpfs /tmp --cap-drop ALL --memory 384m \
    -v "$DIR/repo":/repo -v "$DIR/stack":/stack:ro -v "$DIR/secrets":/secrets:ro -v sbt-work:/work \
    -e PGHOST=sbt-pg -e PGUSER=admin \
    -e MINIO_ENDPOINT=http://sbt-minio:9000 -e MINIO_BUCKET=firmware \
    -e INFLUX_URL=http://sbt-influx:8086 \
    -e BACKUP_REMOTE_REPOSITORY=s3:http://sbt-minio:9000/remote/stack \
    --entrypoint sleep $IMAGE infinity >/dev/null
}
readings() { flux query 'from(bucket:"tb") |> range(start:0) |> count()' 2>/dev/null | grep -oE '[0-9]+ *$' | tr -d ' ' || true; }

docker build -q -t $IMAGE . >/dev/null
docker network create $NET >/dev/null
docker run -d --name sbt-pg --network $NET --tmpfs /var/lib/postgresql/data -e POSTGRES_USER=admin -e POSTGRES_PASSWORD=pw -e POSTGRES_DB=cmdb_iot postgres:15-alpine >/dev/null
docker run -d --name sbt-minio --network $NET -e MINIO_ROOT_USER=admin -e MINIO_ROOT_PASSWORD=password1 "$MINIO_IMAGE" server /data >/dev/null
docker run -d --name sbt-influx --network $NET -e DOCKER_INFLUXDB_INIT_MODE=setup -e DOCKER_INFLUXDB_INIT_USERNAME=admin -e DOCKER_INFLUXDB_INIT_PASSWORD=password1 \
  -e DOCKER_INFLUXDB_INIT_ORG=o -e DOCKER_INFLUXDB_INIT_BUCKET=tb -e DOCKER_INFLUXDB_INIT_ADMIN_TOKEN=$TOKEN influxdb:2.10-alpine >/dev/null
mkdir -p "$DIR/repo" "$DIR/stack" "$DIR/secrets"; echo "SETTING=one" > "$DIR/stack/.env"
secret POSTGRES_PASSWORD pw; secret INFLUX_TOKEN $TOKEN; secret OUTBOUND_PROXY ""
secret MINIO_ACCESS_KEY admin; secret MINIO_SECRET_KEY password1; secret BACKUP_REMOTE_ACCESS_KEY outside; secret BACKUP_REMOTE_SECRET_KEY password2
start right-password
for _ in $(seq 60); do
  docker exec sbt-pg psql -qh 127.0.0.1 -U admin -d cmdb_iot -c 'select 1' >/dev/null 2>&1 && flux bucket list >/dev/null 2>&1 && rcl "mkdir m:firmware" >/dev/null 2>&1 && break
  sleep 1
done
pg cmdb_iot 'create database keycloak'; pg cmdb_iot 'create database event_handler'
pg cmdb_iot 'create table devices(id serial primary key, name text); insert into devices(name) select $$dev $$||g from generate_series(1,20000) g; create table empty_one(x int); create view v as select 1'
pg keycloak 'create table client(id int primary key, secret text); insert into client values (1, $$device secret$$)'
pg event_handler 'create table "Odd Name"(x int); insert into "Odd Name" values (7)'
docker exec sbt-backup sh -c 'echo binary > /tmp/fw.bin'; rcl "copyto /tmp/fw.bin m:firmware/platform/profiles/X/fw.bin"
flux write --bucket tb "t,device=d1 v=1 1700000000000000000
t,device=d1 v=2 1700000001000000000"

refuse "container novo começa sem saúde" "último backup" sb health
# Rows keep arriving while the dump is taken: the counts must still match in the restore test
docker exec -d sbt-pg sh -c 'for i in $(seq 3000); do echo "insert into devices(name) values (\$\$live\$\$);"; done | psql -qX -U admin -d cmdb_iot'
rcl "mkdir m:remote"
# The key of the remote copy cannot delete, as behind the lock of the bucket at the provider
docker exec -i sbt-minio sh -c 'export MC_CONFIG_DIR=/tmp/mc; mc -q alias set m http://127.0.0.1:9000 admin password1 && mc -q admin user add m outside password2 && cat > /tmp/p.json && mc -q admin policy create m outside /tmp/p.json && mc -q admin policy attach m outside --user outside && mc -q mb --with-lock m/locked && mc -q retention set --default COMPLIANCE 60d m/locked' >/dev/null <<'JSON'
{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:ListBucket","s3:GetBucketLocation"],"Resource":["arn:aws:s3:::remote","arn:aws:s3:::locked"]},
{"Effect":"Allow","Action":["s3:GetObject","s3:PutObject","s3:GetObjectRetention"],"Resource":["arn:aws:s3:::remote/*","arn:aws:s3:::locked/*"]}]}
JSON
expect "backup com o banco em uso" sb run
expect "saúde depois do backup" sb health
expect "teste de restauração" sb check
expect "nenhuma cópia em claro fica no disco" docker exec sbt-backup sh -c '! ls /work/current/postgres /work/current/env /work/current/secrets /work/influx /work/check 2>/dev/null | grep -q .'
# remote <restic arguments>: opens the copy of this month with nothing but the address, the key and the password
remote() { docker exec sbt-backup sh -c 'AWS_ACCESS_KEY_ID=outside AWS_SECRET_ACCESS_KEY=password2 RESTIC_PASSWORD=$(cat /secrets/BACKUP_PASSWORD) RESTIC_CACHE_DIR=/tmp/c timeout 60 restic --no-lock -r "$BACKUP_REMOTE_REPOSITORY/$(date +%Y-%m)" '"$1"; }
copies() { remote "snapshots --json" | grep -o '"short_id"' | wc -l; }
expect "cópia remota tem os dois backups" [ "$(copies)" = 2 ]

# Remote copy turned on right after a backup: the loop sends what exists at once, or make up would wait for the next hour
docker exec sbt-backup rm /work/state/remote; before=$(sb list | grep -cE '^[0-9a-f]{8} ')
refuse "cópia remota recém-ligada ainda não tem saúde" "cópia remota" sb health
docker exec -d sbt-backup stack-backup loop
for _ in $(seq 40); do sb health >/dev/null 2>&1 && break; sleep 1; done
expect "o serviço envia logo, sem esperar a próxima hora" sb health
[ "$(sb list | grep -cE '^[0-9a-f]{8} ')" = "$before" ] && ok "e sem fazer outro backup" || bad "e sem fazer outro backup"
docker exec sbt-backup pkill -f 'stack-backup loop'

sleep 1; before=$(pg cmdb_iot 'select count(*) from devices')
# sed -i and mv leave a new file in place of the old one
echo "SETTING=two" > "$DIR/stack/new"; mv "$DIR/stack/new" "$DIR/stack/.env"
expect "segundo backup" sb run
# A new machine with the folder of the lost one: its first backup is of an empty stack, in the same hour as the last good one
old=$(sb latest-id); docker exec sbt-backup sh -c 'rm -rf /work/state/*'
expect "primeiro backup numa máquina nova" sb run
expect "não apaga o último da máquina perdida" sh -c "docker exec sbt-backup stack-backup list | grep -q ^$old"
docker exec sbt-backup rm -f /work/state/born
# Two cleanings of the local repository: the remote keeps everything and stays whole
docker exec sbt-backup rm -f /work/state/prune; expect "backup com limpeza local" sb run
docker exec sbt-backup rm -f /work/state/prune; expect "outra limpeza" sb run
[ "$(copies)" -gt "$(sb list | grep -cE '^[0-9a-f]{8} ')" ] && ok "a limpeza local não apaga nada na cópia remota" || bad "a limpeza local não apaga nada na cópia remota"
expect "a cópia remota está inteira" remote "check --read-data"
expect "e abre sozinha, sem a pasta local" sh -c "docker exec sbt-backup sh -c 'AWS_ACCESS_KEY_ID=outside AWS_SECRET_ACCESS_KEY=password2 RESTIC_PASSWORD=right-password RESTIC_CACHE_DIR=/tmp/c restic --no-lock -r \$BACKUP_REMOTE_REPOSITORY/\$(date +%Y-%m) dump --tag stack latest /work/current/env' | grep -q SETTING=two"
rcl "copyto m:remote/stack/$(date +%Y-%m)/config m:remote/kept"; rcl "deletefile m:remote/stack/$(date +%Y-%m)/config"
refuse "cópia remota com defeito reprova o teste" "cópia remota" sb check
rcl "copyto m:remote/kept m:remote/stack/$(date +%Y-%m)/config"
expect "e volta a passar consertada" sb check
expect "backup num destino que perdeu a trava" to remote run
refuse "a saúde acusa a falta da trava" "sem a trava" to remote health
expect "backup num destino travado" to locked run
expect "e a saúde volta" to locked health
docker exec sbt-backup sh -c 'touch -d "2026-01-01 00:00" /work/state/lock'
refuse "trava que não se consegue mais ler também aparece" "não é conferida" to locked health
docker exec sbt-backup sh -c 'rm -f /work/state/lock*'
expect "conferência recém-ligada não derruba a saúde" to locked health
expect "o .env copiado é o atual" docker exec sbt-backup sh -c 'RESTIC_PASSWORD=$(cat /secrets/BACKUP_PASSWORD) RESTIC_CACHE_DIR=/work/cache restic -r /repo dump --tag stack latest /work/current/env | grep -q SETTING=two'
expect "as senhas estão no backup" docker exec sbt-backup sh -c '[ "$(RESTIC_PASSWORD=$(cat /secrets/BACKUP_PASSWORD) RESTIC_CACHE_DIR=/work/cache restic -r /repo dump --tag stack latest /work/current/secrets/POSTGRES_PASSWORD)" = pw ]'
expect "e fora do docker inspect" sh -c '! docker inspect sbt-backup | grep -q -e right-password -e '"$TOKEN"

pg cmdb_iot 'drop table devices'; pg keycloak 'update client set secret=$$lost$$'; docker exec sbt-pg dropdb -U admin event_handler
rcl "delete m:firmware"; flux delete --bucket tb --start 1970-01-01T00:00:00Z --stop 2100-01-01T00:00:00Z
refuse "backup inexistente não mexe em nada" "não encontrado" sb restore 00000000
[ "$(pg keycloak 'select secret from client')" = lost ] && ok "banco intacto depois da recusa" || bad "banco intacto depois da recusa"
expect "restauração com telemetria" sb restore latest influx
[ "$(pg cmdb_iot 'select count(*) from devices')" = "$before" ] && ok "todas as $before linhas voltaram" || bad "linhas de devices"
[ "$(pg keycloak 'select secret from client')" = "device secret" ] && ok "segredo do device voltou" || bad "segredo do device"
[ "$(pg event_handler 'select x from "Odd Name"')" = 7 ] && ok "banco apagado voltou" || bad "banco apagado"
[ "$(pg cmdb_iot "insert into devices(name) values ('next') returning id > $((before - 1))")" = t ] && ok "a sequência de ids continua" || bad "sequência"
[ "$(rcl 'cat m:firmware/platform/profiles/X/fw.bin')" = binary ] && ok "binário do MinIO voltou" || bad "binário do MinIO"
[ "$(readings)" = 2 ] && ok "telemetria voltou" || bad "telemetria: $(readings)"

docker stop -t 1 sbt-minio >/dev/null
refuse "MinIO fora: o backup acusa o erro" "MinIO" timeout 90 docker exec sbt-backup stack-backup run
docker start sbt-minio >/dev/null
start wrong-password
refuse "senha errada não cria outro repositório" "não abre" sb run
start right-password
f=$(find "$DIR/repo/data" -type f -size +1k | head -1); chmod u+w "$f"; printf 'broken' | dd of="$f" bs=1 seek=100 conv=notrunc 2>/dev/null
docker exec sbt-backup rm -rf /work/cache
refuse "repositório corrompido reprova o teste" "ERRO" sb check
refuse "e a saúde mostra" "teste de restauração" sb health

[ $fails -eq 0 ] && echo "TUDO CERTO" || { echo "$fails falha(s)"; exit 1; }
