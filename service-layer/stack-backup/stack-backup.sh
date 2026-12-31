#!/usr/bin/env bash
# Backup of the whole stack in an encrypted restic repository. Usage: stack-backup loop|run|list|check|restore|health
set -euo pipefail

WORK=/work
CUR=$WORK/current
INFLUX=$WORK/influx
STATE=$WORK/state
read -ra DBS <<<"${BACKUP_DATABASES:-cmdb_iot keycloak event_handler}"
EVERY_S="${BACKUP_INTERVAL_S:-3600}"
KEEP=(--keep-hourly 24 --keep-daily 7 --keep-weekly 4 --keep-monthly 6)

for secret in BACKUP_PASSWORD POSTGRES_PASSWORD MINIO_ACCESS_KEY MINIO_SECRET_KEY INFLUX_TOKEN \
  BACKUP_REMOTE_ACCESS_KEY BACKUP_REMOTE_SECRET_KEY OUTBOUND_PROXY; do
  printf -v "$secret" %s "$(cat "/secrets/$secret")"
done
export PGHOST PGUSER PGPASSWORD="$POSTGRES_PASSWORD" PGCONNECT_TIMEOUT=10
export RESTIC_REPOSITORY=/repo RESTIC_PASSWORD="${BACKUP_PASSWORD:?}" RESTIC_CACHE_DIR=$WORK/cache RESTIC_HOST=stack
export RCLONE_CONFIG=/dev/null RCLONE_CONFIG_MINIO_TYPE=s3 RCLONE_CONFIG_MINIO_PROVIDER=Minio \
  RCLONE_CONFIG_MINIO_ENDPOINT="$MINIO_ENDPOINT" RCLONE_CONFIG_MINIO_ACCESS_KEY_ID="$MINIO_ACCESS_KEY" \
  RCLONE_CONFIG_MINIO_SECRET_ACCESS_KEY="$MINIO_SECRET_KEY"

# Rows of every table of the current database, one "schema.table=n" per line
COUNTS="select table_schema||'.'||table_name||'='||(xpath('/row/c/text()', query_to_xml(format('select count(*) c from %I.%I', table_schema, table_name), false, true, '')))[1]::text
from information_schema.tables where table_type='BASE TABLE' and table_schema not in ('pg_catalog','information_schema') order by 1;"

log() { echo "$(date -Is) $*"; }
mark() { date +%s > "$STATE/$1"; }
age() { echo $(( $(date +%s) - $(cat "$STATE/$1" 2>/dev/null || echo 0) )); }
fail() { log "ERRO: $*" >&2; exit 1; }
# busybox flock has no timeout: up to 30 min for the one that is running
locked() {
  exec 9>"$WORK/lock"
  local i
  for i in $(seq 1800); do flock -n 9 && return; [ "$i" -gt 1 ] || log "esperando o que está em andamento"; sleep 1; done
  fail "outro backup ou restauração em andamento"
}

repo_ready() {
  [ -w /repo ] || fail "a pasta de backup (BACKUP_DIR) não aceita escrita pelo uid $(id -u)"
  if [ ! -f /repo/config ]; then restic init -q; log "repositório criado"; fi
  restic cat config >/dev/null 2>&1 || fail "o repositório não abre com a BACKUP_PASSWORD atual"
  restic unlock -q
}

# The row counts and the dump read the same instant of the database, so the restore test can compare them exactly
dump_db() {
  local db=$1 snap line
  coproc TX { psql -qXAt -v ON_ERROR_STOP=1 -d "$db"; }
  local in=${TX[1]} out=${TX[0]}
  printf '%s\n' "begin isolation level repeatable read read only;" "select pg_export_snapshot();" >&"$in"
  read -r -t 30 snap <&"$out" || return 1
  pg_dump -Fc -Z0 --snapshot="$snap" -f "$CUR/postgres/$db.dump" "$db" || return 1
  # A query, not \echo: psql holds the output of \echo in its buffer
  printf '%s\n' "$COUNTS" "select 'END';" >&"$in"
  while read -r -t 120 line <&"$out" && [ "$line" != END ]; do echo "$line"; done > "$CUR/postgres/$db.counts"
  [ "$line" = END ] || return 1
  printf '%s\n' "commit;" '\q' >&"$in"
  wait "$TX_PID"
}

backup_stack() {
  rm -rf "$CUR/postgres" "$CUR/secrets"; mkdir -p "$CUR/postgres" "$CUR/minio"
  local db
  for db in "${DBS[@]}"; do dump_db "$db" || fail "dump do banco $db"; done
  rclone sync -q "minio:$MINIO_BUCKET" "$CUR/minio" || fail "cópia do MinIO"
  find "$CUR/minio" -type f | wc -l > "$CUR/minio.count"
  cp /stack/.env "$CUR/env"; cp -R /secrets "$CUR/secrets"
  restic backup -q --tag stack "$CUR" || fail "gravação no repositório"
  # The clear copies hold every secret of the stack: they live only while the snapshot is written
  rm -rf "$CUR/postgres" "$CUR/env" "$CUR/secrets"
}

backup_influx() {
  rm -rf "$INFLUX"
  influx backup "$INFLUX" --host "$INFLUX_URL" --token "$INFLUX_TOKEN" >/dev/null && restic backup -q --tag influx "$INFLUX"
  local rc=$?; rm -rf "$INFLUX"; return $rc
}

# The remote is a plain copy of the repository files, in one folder per month, and nothing there is ever deleted or
# rewritten: the bucket can lock every object for longer than a month, and even who has this key cannot erase the copies.
# Old months leave by a lifecycle rule of the provider. These commands are the only ones that use the proxy
remote_folder() { echo "${BACKUP_REMOTE_REPOSITORY%/}/$(date +%Y-%m)"; }
outside() { timeout 1800 env ${OUTBOUND_PROXY:+HTTPS_PROXY="$OUTBOUND_PROXY"} "$@"; }

# out <rclone command>: "out:" is the bucket of the remote
out() {
  local url=${BACKUP_REMOTE_REPOSITORY#s3:}
  outside env RCLONE_CONFIG_OUT_TYPE=s3 RCLONE_CONFIG_OUT_PROVIDER=Other RCLONE_CONFIG_OUT_ENDPOINT="${url%"/${url#*://*/}"}" \
    RCLONE_CONFIG_OUT_ACCESS_KEY_ID="${BACKUP_REMOTE_ACCESS_KEY:-}" RCLONE_CONFIG_OUT_SECRET_ACCESS_KEY="${BACKUP_REMOTE_SECRET_KEY:-}" \
    RCLONE_CONFIG_OUT_NO_CHECK_BUCKET=true rclone "$@"
}

copy_remote() {
  local target part
  target=$(remote_folder); target=${target#*://*/}
  # --fast-list: about 10 listings an hour instead of 260, and the provider charges per listing
  # Snapshots last: an interrupted copy never shows a backup whose data has not arrived
  for part in config keys data index snapshots; do
    out copy -q --ignore-existing --fast-list --include "/$part" --include "/$part/**" /repo "out:$target" || return 1
  done
  mark remote
}

# With BACKUP_REMOTE_LOCK_DAYS, the newest file there must have come out locked for that long: a bucket that lost its rule
# keeps taking copies that anyone with the key could erase, and nothing else would show it
check_lock() {
  [ -n "${BACKUP_REMOTE_LOCK_DAYS:-}" ] || { rm -f "$STATE/lock"; return 0; }
  local target newest info until
  target=$(remote_folder); target=${target#*://*/}
  newest=$(find /repo/snapshots -type f -exec stat -c '%Y %n' {} + | sort -n | tail -1); newest=${newest##*/}
  info=$(out lsjson --metadata "out:$target/snapshots/$newest") || { log "AVISO: a trava da cópia remota não foi conferida" >&2; [ -e "$STATE/lock" ] || echo pendente > "$STATE/lock"; return 0; }
  until=$(grep -o '"object-lock-retain-until-date":"[^"]*"' <<<"$info" | cut -d'"' -f4 || true)
  # A day of slack for the time of the copy itself; both are UTC in the same format
  if [[ "$until" > "$(date -u -d "@$(( $(date +%s) + (BACKUP_REMOTE_LOCK_DAYS - 1) * 86400 ))" +%Y-%m-%dT%H:%M:%S)" ]]; then echo ok > "$STATE/lock"
  else echo falhou > "$STATE/lock"; log "ERRO: a cópia remota chegou sem a trava de $BACKUP_REMOTE_LOCK_DAYS dias (até: ${until:-sem trava})" >&2; fi
}

# First copy to a remote that was just turned on; the hourly backup does the next ones
first_copy() {
  locked; repo_ready
  if copy_remote; then log "primeira cópia remota gravada"; check_lock
  else log "AVISO: a cópia remota falhou, nova tentativa em 5 min; a local está gravada" >&2; fi
}

# Reads the structure, not every byte: the data was verified in the local repository it came from
check_remote() {
  outside env AWS_ACCESS_KEY_ID="${BACKUP_REMOTE_ACCESS_KEY:-}" AWS_SECRET_ACCESS_KEY="${BACKUP_REMOTE_SECRET_KEY:-}" \
    restic --no-lock -r "$(remote_folder)" check -q
}

run() {
  locked; mkdir -p "$STATE"; repo_ready
  # Of a new machine; one that was already running has no such mark
  [ -e "$STATE/stack" ] || mark born
  local start; start=$(date +%s)
  backup_stack
  mark stack
  if [ "$(age influx)" -ge 82800 ]; then
    if backup_influx; then mark influx; else log "AVISO: a telemetria (InfluxDB) não foi copiada" >&2; fi
  fi
  # A new machine cleans nothing for a week: its empty backups would take the place of the good ones of the lost machine
  if [ "$(age prune)" -ge 82800 ] && [ "$(age born)" -ge 604800 ]; then restic forget -q --group-by tags "${KEEP[@]}" --prune && mark prune; fi
  if [ -n "${BACKUP_REMOTE_REPOSITORY:-}" ]; then
    if copy_remote; then check_lock
    else log "AVISO: a cópia remota falhou; a local está gravada" >&2; fi
  fi
  log "backup gravado em $(( $(date +%s) - start )) s, repositório com $(du -sh /repo | cut -f1)"
}

# Restores the last snapshot into a throwaway Postgres inside this container and compares every table
check() {
  locked; mkdir -p "$STATE"; echo falhou > "$STATE/check_result"
  local dir=$WORK/check db
  # Not local: the exit trap runs after this function is gone
  CHECK_DIR=$dir
  trap 'pg_ctl -s -D "$CHECK_DIR/pg" -m immediate stop >/dev/null 2>&1 || true; rm -rf "$CHECK_DIR"' EXIT
  rm -rf "$dir"; mkdir -p "$dir"
  restic check -q --read-data || fail "repositório com defeito"
  restic restore -q --tag stack latest --target "$dir/files" || fail "leitura do último backup"
  local files=$dir/files$CUR
  cp -R /usr/share/pg-empty "$dir/pg"; chmod -R go= "$dir/pg"
  pg_ctl -s -D "$dir/pg" -l "$dir/pg.log" -o "-k $dir -c listen_addresses='' -c shared_buffers=16MB -c fsync=off" -w start \
    || { cat "$dir/pg.log" >&2; fail "Postgres temporário"; }
  for db in "${DBS[@]}"; do
    PGHOST=$dir PGUSER=postgres createdb "$db"
    PGHOST=$dir PGUSER=postgres pg_restore --no-owner --no-acl --exit-on-error -d "$db" "$files/postgres/$db.dump" || fail "restauração de $db"
    PGHOST=$dir PGUSER=postgres psql -qXAt -d "$db" -c "$COUNTS" | diff "$files/postgres/$db.counts" - || fail "$db voltou diferente"
    [ -s "$files/postgres/$db.counts" ] || fail "$db está sem tabelas no backup"
    log "$db: $(wc -l < "$files/postgres/$db.counts") tabelas iguais"
  done
  [ "$(find "$files/minio" -type f | wc -l)" = "$(cat "$files/minio.count")" ] || fail "arquivos do MinIO faltando"
  [ -s "$files/env" ] || fail ".env ausente do backup"
  # A backup from before the passwords left the .env has them there
  [ -s "$files/secrets/POSTGRES_PASSWORD" ] || grep -q '^POSTGRES_PASSWORD=.' "$files/env" || fail "senhas ausentes do backup"
  # Only a copy of this month that was already sent: on the 1st it may not have started
  if [ -n "${BACKUP_REMOTE_REPOSITORY:-}" ] && [ "$(date -r "$STATE/remote" +%Y-%m 2>/dev/null)" = "$(date +%Y-%m)" ]; then
    check_remote || fail "a cópia remota não abre ou está com defeito"
    log "cópia remota: ok"
  fi
  mark check; echo ok > "$STATE/check_result"
  log "teste de restauração: ok"
}

# Each database is restored beside the current one and swapped only when complete: a failure changes nothing
restore() {
  local snapshot=$1 with_influx=${2:-} dir=$WORK/restore db
  locked; repo_ready
  RESTORE_DIR=$dir; trap 'rm -rf "$RESTORE_DIR"' EXIT
  rm -rf "$dir"; mkdir -p "$dir"
  restic restore -q --tag stack "$snapshot" --target "$dir" || fail "backup $snapshot não encontrado"
  local files=$dir$CUR
  for db in "${DBS[@]}"; do
    dropdb --if-exists "${db}_new" 2>/dev/null; createdb "${db}_new"
    pg_restore --no-owner --no-acl --exit-on-error -d "${db}_new" "$files/postgres/$db.dump" || fail "restauração de $db; nada foi trocado"
  done
  for db in "${DBS[@]}"; do
    dropdb --if-exists --force "$db"
    psql -qX -v ON_ERROR_STOP=1 -d postgres -c "alter database \"${db}_new\" rename to \"$db\""
    log "$db restaurado"
  done
  # copy, not sync: a file newer than the backup stays, and the govApi removes orphans by itself
  rclone copy -q "$files/minio" "minio:$MINIO_BUCKET"
  log "MinIO restaurado"
  if [ "$with_influx" = influx ]; then
    restic restore -q --tag influx latest --target "$dir" || fail "não há backup da telemetria"
    influx restore "$dir$INFLUX" --full --host "$INFLUX_URL" --token "$INFLUX_TOKEN" >/dev/null
    log "telemetria restaurada"
  fi
}

health() {
  local problems=()
  [ "$(age stack)" -le $(( EVERY_S * 2 + 600 )) ] || problems+=("último backup bom há $(( $(age stack) / 60 )) min")
  [ "$(age influx)" -le 180000 ] || problems+=("telemetria sem cópia há mais de 2 dias")
  [ "$(cat "$STATE/check_result" 2>/dev/null)" != falhou ] || problems+=("o teste de restauração falhou")
  if [ -n "${BACKUP_REMOTE_REPOSITORY:-}" ]; then
    [ "$(age remote)" -le $(( EVERY_S * 4 + 600 )) ] || problems+=("cópia remota atrasada")
    [ "$(cat "$STATE/lock" 2>/dev/null)" != falhou ] || problems+=("a cópia remota está chegando sem a trava")
    # The file is only written after an answer: an old one means the lock cannot be read any more, and "ok" would hide it
    [ -z "${BACKUP_REMOTE_LOCK_DAYS:-}" ] || [ ! -e "$STATE/lock" ] || [ $(( $(date +%s) - $(stat -c %Y "$STATE/lock") )) -le $(( EVERY_S * 4 + 600 )) ] \
      || problems+=("a trava da cópia remota não é conferida há mais de 4 h")
  fi
  if [ ${#problems[@]} -gt 0 ]; then printf '%s\n' "${problems[@]}"; exit 1; fi
  echo ok
}

# Each step is its own process: a failure is logged and tried again, the loop never dies
loop() {
  trap 'exit 0' TERM INT
  mkdir -p "$STATE"
  while true; do
    if [ "$(age stack)" -ge "$EVERY_S" ]; then
      "$0" run || { sleep 300 & wait $!; continue; }
    fi
    if [ -n "${BACKUP_REMOTE_REPOSITORY:-}" ] && [ ! -f "$STATE/remote" ] && [ "$(age remote_try)" -ge 300 ]; then
      mark remote_try; "$0" first_copy || true
    fi
    if [ "$(age check)" -ge 604800 ] && [ "$(age check_try)" -ge 21600 ]; then mark check_try; "$0" check || true; fi
    sleep 60 & wait $!
  done
}

case "${1:-}" in
  loop|run|check|health|first_copy) "$1" ;;
  list) restic snapshots --compact ;;
  latest-id) restic snapshots --tag stack latest --json | grep -o '"short_id":"[0-9a-f]*"' | tail -1 | cut -d'"' -f4 ;;
  restore) restore "${2:?snapshot}" "${3:-}" ;;
  *) fail "uso: stack-backup loop|run|list|check|restore <snapshot> [influx]|health" ;;
esac
