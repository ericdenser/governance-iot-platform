#!/usr/bin/env bash
# Puts the stack back to a snapshot: stops who writes, restores, starts again.
# Usage (through make): SNAPSHOT=latest [INFLUX=1] [CONFIRM=restaurar] [SKIP_SAFETY=1] scripts/restore.sh
set -euo pipefail

cd "$(dirname "$0")/.."
# name <variable> <default>: container name from the .env
name() {
  local v
  v=$({ grep -E "^$1=" .env || true; } | tail -1 | cut -d= -f2- | tr -d '\r')
  echo "${v:-$2}"
}

SNAPSHOT="${SNAPSHOT:?informe SNAPSHOT=latest ou o id mostrado por make backup-list}"
BACKUP=iot-backup
# Stop order: who receives requests first, Keycloak last. The start is the reverse
WRITERS=("$(name BFF_CONTAINER_NAME bff)" "$(name GOVAPI_CONTAINER_NAME govapi)" "$(name EVENT_HANDLER_CONTAINER_NAME event-handler)" iot-keycloak)
if [ "${INFLUX:-}" = 1 ]; then WRITERS=("$(name DATALOGGER_CONTAINER_NAME iot-datalogger)" "${WRITERS[@]}"); fi

docker inspect "$BACKUP" >/dev/null 2>&1 || { echo "O container $BACKUP não está no ar. Rode make up antes." >&2; exit 1; }

echo "Isto troca os bancos (devices, usuários, grupos, eventos) pelos do backup '$SNAPSHOT'."
echo "O que mudou depois dele se perde; device provisionado depois dele precisa ser provisionado de novo."
if [ "${INFLUX:-}" = 1 ]; then echo "A telemetria também volta ao último backup diário."; fi
if [ "${CONFIRM:-}" != restaurar ]; then
  read -rp "Digite 'restaurar' para continuar: " CONFIRM
  [ "$CONFIRM" = restaurar ] || { echo "Cancelado."; exit 1; }
fi

# The id is fixed now: after the safety backup, "latest" would be the safety backup itself
if [ "$SNAPSHOT" = latest ]; then SNAPSHOT=$(docker exec "$BACKUP" stack-backup latest-id); fi
if [ "${SKIP_SAFETY:-}" != 1 ]; then
  echo "Guardando o estado atual antes (SKIP_SAFETY=1 pula, se o banco atual estiver quebrado)..."
  docker exec "$BACKUP" stack-backup run
fi

stopped=()
start_all() {
  local i
  for ((i = ${#stopped[@]} - 1; i >= 0; i--)); do docker start "${stopped[i]}" >/dev/null; done
}
# A failed restore still brings the services back
trap start_all EXIT
for c in "${WRITERS[@]}"; do
  if [ "$(docker inspect -f '{{.State.Running}}' "$c" 2>/dev/null)" = true ]; then
    docker stop "$c" >/dev/null
    stopped+=("$c")
  fi
done
if [ "${INFLUX:-}" = 1 ]; then
  docker exec "$BACKUP" stack-backup restore "$SNAPSHOT" influx
else
  docker exec "$BACKUP" stack-backup restore "$SNAPSHOT"
fi
trap - EXIT
start_all

for c in "${stopped[@]}"; do
  health=
  for _ in $(seq 90); do
    health=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}healthy{{end}}' "$c")
    [ "$health" = healthy ] && break
    sleep 2
  done
  [ "$health" = healthy ] || { echo "$c não ficou saudável; veja docker logs $c" >&2; exit 1; }
  echo "$c no ar"
done
# The tokens come back with InfluxDB too: the data-access one may be newer than the backup
if [ "${INFLUX:-}" = 1 ]; then make --no-print-directory influx-read-token; fi
echo "Restaurado: $SNAPSHOT"
