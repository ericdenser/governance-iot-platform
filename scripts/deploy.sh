#!/usr/bin/env bash
# Takes this machine to a published version, code and images together, and brings it back if the check afterwards fails.
# Usage (through make): deploy.sh deploy [commit] | rollback
#   FORCE=1      deploys even with the stack already failing the check (then nothing comes back by itself)
#   NO_RETURN=1  accepts a version the previous one cannot follow (database of the infra or a breaking migration)
set -euo pipefail
cd "$(dirname "$0")/.."
# The containers run with other users and read files of this folder
umask 022

ROOT=$PWD
BRANCH=alt/oauth2-jwt
# current and previous: "<commit> <image version>"; running: the same, of the last good one, while a deploy is on its way
STATE=$ROOT/.deploy
LOG=$STATE/last.log
MARK='no-rollback:'
MIN_GB=${DEPLOY_MIN_GB:-5}

say() { printf '\n=== %s\n' "$*"; }
fail() { echo "ERRO: $*" >&2; exit 1; }
env_value() { { grep -E "^$1=" .env || true; } | tail -1 | cut -d= -f2- | tr -d '\r'; }
# Only these commands leave through the proxy: exported to all, it would end up inside the containers
with_proxy() {
  local proxy; proxy=$(scripts/secrets.sh get OUTBOUND_PROXY)
  if [ -n "$proxy" ]; then HTTPS_PROXY=$proxy https_proxy=$proxy "$@"; else "$@"; fi
}

here() { local v; v=$(env_value IMAGE_VERSION); echo "$(git rev-parse HEAD) ${v:-local}"; }
label() { local c=${1% *} v=${1#* }; if [ "$v" = local ]; then echo "${c::7} (imagens compiladas aqui)"; else echo "$v"; fi; }

set_images() {
  sed -i '/^IMAGE_REPO=/d; /^IMAGE_VERSION=/d' .env
  [ "$1" != local ] || return 0
  [ -z "$(tail -c 1 .env)" ] || echo >> .env
  printf 'IMAGE_REPO=%s\nIMAGE_VERSION=%s\n' "$REPO" "$1" >> .env
}

monitoring_on() { [ -n "$(docker ps -q --filter name=iot-monitoring-)" ]; }
# Compose files of a version, given the folder where its code is
composes() {
  echo docker-compose.yml
  git -C "$1" ls-files 'application-layer/*docker-compose.yml' 'service-layer/*docker-compose.yml' | grep -vE '/agent-(grpc|json)/'
  if monitoring_on; then echo monitoring/docker-compose.yml; fi
}
# images <folder> <version>: every image that version needs on this machine
images() {
  local tmp f; tmp=$(mktemp)
  grep -vE '^IMAGE_(REPO|VERSION)=' .env > "$tmp"
  if [ "$2" != local ]; then printf '\nIMAGE_REPO=%s\nIMAGE_VERSION=%s\n' "$REPO" "$2" >> "$tmp"; fi
  { for f in $(composes "$1"); do docker compose --env-file "$tmp" -f "$1/$f" config --images; done
    env_value MC_IMAGE; } | sed '/^$/d' | sort -u
  rm -f "$tmp"
}
# Images of the infra whose data an older version may not open again
one_way_images() {
  docker compose --env-file .env -f "$1/docker-compose.yml" config --format json | python3 -I -c '
import json, sys
services = json.load(sys.stdin)["services"]
print(*(services[n]["image"] for n in ("postgres", "keycloak", "influxdb", "minio") if n in services), sep="\n")'
}

# Why the older of two versions cannot run after the newer one; empty when it can
no_way_back() {
  local from=$1 to=$2 folder=$3 f c
  diff <(one_way_images "$ROOT") <(one_way_images "$folder") | sed -n 's/^[<>] /imagem com dados que muda: /p' || true
  while read -r f; do
    for c in "$from" "$to"; do
      if grep -q -- "-- $MARK" <<< "$(git show "$c:$f" 2>/dev/null)"; then echo "migration sem volta: $(basename "$f")"; break; fi
    done
  done < <(git diff --name-only "$from" "$to" -- '*/db/migration/*.sql')
}

# Compose does not notice that a mounted file changed, so whoever reads one of them is created again
drop_outdated() {
  local f service changed; changed=$(git diff --name-only "$1" "$2")
  for f in $(composes "$ROOT"); do
    while read -r service; do
      docker compose --env-file .env -f "$f" rm -sf "$service"
    done < <(docker compose --env-file .env -f "$f" config --format json | CHANGED=$changed ROOT=$ROOT python3 -I -c '
import json, os, sys
root, changed = os.environ["ROOT"] + "/", os.environ["CHANGED"].split("\n")
for name, service in json.load(sys.stdin)["services"].items():
    mounts = [v["source"][len(root):] for v in service.get("volumes", []) if v["type"] == "bind" and v["source"].startswith(root)]
    if any(c == m or c.startswith(m + "/") for m in mounts if m for c in changed if c):
        print(name)')
  done
}

# metrics <variable with the container name> <default> <port>
metrics() {
  local name; name=$(env_value "$1")
  docker exec "${name:-$2}" wget -qO- "http://localhost:$3/actuator/prometheus" 2>/dev/null || true
}
# 1 when some device gave a sign in the last 5 minutes
online() { metrics GOVAPI_CONTAINER_NAME govapi 9182 | awk '/^gov_devices\{state="online"/ {n = $2} END {print (n > 0) + 0}'; }
# Messages received, how many were telemetry, readings saved; the services add to them once a minute
numbers() {
  { metrics AGENT_MQTT_CONTAINER_NAME agent-mqtt 9187; metrics DATALOGGER_CONTAINER_NAME iot-datalogger 9181; } \
    | awk '/^gov_messages_total\{kind="(status|telemetry)"/ {m += $2} /^gov_messages_total\{kind="telemetry"/ {t += $2}
           /^gov_readings_total\{result="written"/ {r += $2} END {printf "%d %d %d\n", m, t, r}'
}
# Something arrived between two readings of the numbers and, if telemetry did, it was saved
arriving() { awk -v a="$1" -v b="$2" 'BEGIN {split(a, x); split(b, y); exit !(y[1] > x[1] && (y[2] == x[2] || y[3] > x[3]))}'; }

# switch_to "<commit> <images>": everything is already on this machine, nothing here depends on the network
switch_to() {
  local commit=${1% *} old; old=$(git rev-parse HEAD)
  git checkout -q --detach "$commit"
  set_images "${1#* }"
  make --no-print-directory init-secrets
  drop_outdated "$old" "$commit"
  make --no-print-directory up
  if [ "$MONITORING" = 1 ]; then make --no-print-directory monitoring-up; fi
}

# verify <1 when devices were online>: the check of the version that is running, and the data is arriving again
verify() {
  local start now
  if [ -f tests/deploy/check.py ]; then python3 tests/deploy/check.py; else echo "Esta versão não tem a conferência; vale o estado dos containers."; fi
  [ "$1" = 1 ] || return 0
  echo "Havia device online. Esperando os dados voltarem a chegar..."
  start=$(numbers)
  # As long as a device may be silent and still count as online, plus the minute of the numbers
  for _ in $(seq $(( ${DEPLOY_DATA_WAIT_S:-360} / 2 ))); do
    sleep 2; now=$(numbers)
    if arriving "$start" "$now"; then echo "  ok    os dados voltaram a chegar"; return 0; fi
  done
  echo "  FALHA havia device online antes e agora não chega nada (mensagens, telemetrias, leituras gravadas: $start para $now)"
  return 1
}

# arrive "<commit> <images>" <devices online 0|1> <hardening 0|1>
arrive() {
  say "Trocando para $(label "$1")"
  switch_to "$1"
  if [ "$3" = 1 ]; then make --no-print-directory keycloak-hardening; fi
  say "Conferindo"
  verify "$2"
}
# Any step that fails stops the others; the result is in RC. Never call it inside an if, where bash ignores set -e
attempt() { set +e; (set -e; "$@"); RC=$?; set -e; }

keep_logs() {
  local dir c; dir=$STATE/failed-${1#* }; mkdir -p "$dir"
  # Only the containers of this installation: the machine may have other projects
  for c in $(docker ps -a --format '{{.Label "com.docker.compose.project.working_dir"}}\t{{.Names}}' | awk -F'\t' -v r="$ROOT" '$1 == r || index($1, r "/") == 1 {print $2}'); do
    docker logs --tail 400 "$c" > "$dir/$c.log" 2>&1 || true
  done
  echo "Logs dos containers guardados em ${dir#"$ROOT/"}"
}

# The published images of versions that are neither this one nor the previous
remove_old_images() {
  local image tag
  while read -r image; do
    tag=${image##*:}
    if [[ "$tag" =~ ^[0-9a-f]{7}$ ]] && [ "$tag" != "${1#* }" ] && [ "$tag" != "${2#* }" ]; then docker rmi "$image" >/dev/null 2>&1 || true; fi
  done < <(docker images --format '{{.Repository}}:{{.Tag}}' | grep "^$REPO/" || true)
}

# Runs apart from the terminal. go <deploy|rollback> <from> <to> <can come back 0|1>
go() {
  local kind=$1 from=$2 to=$3 back=$4 expected harden=0 unfinished=0
  if [ -f "$STATE/running" ]; then unfinished=1; fi
  expected=$(online)
  if [ "$kind" = deploy ]; then
    say "Backup"
    make --no-print-directory backup || fail "sem backup não continuo. Nada mudou."
  fi
  say "Baixando a versão $(label "$to") (nada parou ainda)"
  # What is already here stays usable without a network
  while read -r image; do
    docker image inspect "$image" >/dev/null 2>&1 || echo "$image"
  done < "$STATE/images" | xargs -r -P 3 -n 1 docker pull -q || fail "nem todas as imagens baixaram. Nada mudou."
  if ! git diff --quiet "${from% *}" "${to% *}" -- scripts/keycloak-hardening.sh deploy/keycloak && [ "$kind" = deploy ]; then harden=1; fi

  if [ "$unfinished" = 0 ]; then echo "$from" > "$STATE/running"; fi
  attempt arrive "$to" "$expected" "$harden"
  if [ "$RC" = 0 ]; then
    if [ "$unfinished" = 0 ] || [ "$kind" = deploy ]; then echo "$from" > "$STATE/previous"; fi
    echo "$to" > "$STATE/current"; rm -f "$STATE/running"
    echo "$(date '+%F %T') $kind: $(label "$from") para $(label "$to")" >> "$STATE/history"
    remove_old_images "$to" "$(cat "$STATE/previous" 2>/dev/null || echo "$from")"
    say "Pronto: versão $(label "$to") no ar. Para voltar: make rollback"
    return 0
  fi

  say "A versão $(label "$to") falhou"
  keep_logs "$to"
  echo "$(date '+%F %T') $kind: $(label "$to") falhou" >> "$STATE/history"
  if [ "$back" = 0 ] || [ "$kind" = rollback ]; then
    echo "Não volto sozinho neste caso. Veja o motivo acima; make rollback tenta $(label "$from") e make restore volta os bancos."
    return 1
  fi
  attempt arrive "$from" "$expected" 0
  if [ "$RC" = 0 ]; then
    rm -f "$STATE/running"; echo "$from" > "$STATE/current"
    say "A versão $(label "$to") NÃO entrou. $(label "$from") está de volta e funcionando"
  else
    say "ATENÇÃO: a volta para $(label "$from") também falhou. A stack precisa de você: make status, make logs SVC=..."
  fi
  return 1
}

# A dropped SSH session or a Ctrl+C must not leave the machine between two versions
apart() {
  local pid
  : > "$LOG"
  setsid bash "$ROOT/scripts/deploy.sh" --go "$@" >> "$LOG" 2>&1 < /dev/null &
  pid=$!
  trap 'echo; echo "O trabalho continua sem este terminal. Para acompanhar: tail -f .deploy/last.log"; exit 130' INT
  tail -n +1 -f --pid="$pid" "$LOG" &
  local viewer=$!
  if wait "$pid"; then rc=0; else rc=$?; fi
  wait "$viewer" || true
  return "$rc"
}

newest_published() {
  local c
  for c in $(git log -30 --format=%h --abbrev=7 "origin/$BRANCH"); do
    if with_proxy docker manifest inspect "$REPO/iot-spa:$c" >/dev/null 2>&1; then echo "$c"; return; fi
  done
}

main() {
  local kind=$1 version=${2:-} from to commit folder reasons back=1 free dirty
  mkdir -p "$STATE"; chmod 700 "$STATE"
  exec 9> "$STATE/lock"
  flock -n 9 || fail "já há um deploy em andamento. Para acompanhar: tail -f .deploy/last.log"
  [ "$(docker inspect -f '{{.State.Running}}' iot-postgres 2>/dev/null)" = true ] || fail "a stack não está no ar. Primeira instalação: make setup."
  dirty=$(git status --porcelain --untracked-files=no)
  [ -z "$dirty" ] || fail "há arquivos do projeto alterados nesta máquina; o deploy troca o código e não pode passar por cima deles:
$dirty
O que for só desta máquina vira variável no .env. Para descartar uma alteração: git checkout -- <arquivo>"
  from=$(here)
  if [ -f "$STATE/running" ]; then
    from=$(cat "$STATE/running")
    echo "AVISO: uma troca anterior parou no meio. A última versão boa é $(label "$from")."
  fi

  if [ "$kind" = rollback ]; then
    if [ -f "$STATE/running" ]; then to=$from
    elif [ -f "$STATE/previous" ]; then to=$(cat "$STATE/previous")
    else fail "não há versão anterior registrada por um make deploy."; fi
    commit=${to% *}
  else
    with_proxy git fetch -q origin "+refs/heads/$BRANCH:refs/remotes/origin/$BRANCH" || fail "não consegui buscar o código no GitHub."
    if [ -z "$version" ]; then
      version=$(newest_published)
      [ -n "$version" ] || fail "nenhum dos últimos 30 commits de $BRANCH tem imagem em $REPO."
    fi
    [[ "$version" =~ ^[0-9a-f]{7,40}$ ]] || fail "versão é o commit, como em git log --oneline: '$version' não serve."
    commit=$(git rev-parse -q --verify "$version^{commit}") || fail "o commit $version não existe."
    git merge-base --is-ancestor "$commit" "origin/$BRANCH" || fail "$version não faz parte de $BRANCH."
    to="$commit ${commit::7}"
    if [ "$to" = "$(here)" ] && [ ! -f "$STATE/running" ]; then echo "Já está na versão $(label "$to")."; return 0; fi
    with_proxy docker manifest inspect "$REPO/iot-spa:${commit::7}" >/dev/null 2>&1 \
      || fail "a versão ${commit::7} não tem imagens publicadas. O CI terminou? Um commit só de documentação não publica."
  fi

  folder=$(mktemp -d)
  # shellcheck disable=SC2064
  trap "git worktree remove --force '$folder' 2>/dev/null || true" EXIT
  git worktree add -q --detach "$folder" "$commit"
  images "$folder" "${to#* }" > "$STATE/images"
  reasons=$(no_way_back "${from% *}" "$commit" "$folder")
  git worktree remove --force "$folder"; trap - EXIT
  if [ -n "$reasons" ]; then
    printf 'Entre %s e %s há mudança que a versão mais antiga não acompanha:\n%s\n' "$(label "$from")" "$(label "$to")" "$reasons"
    [ "${NO_RETURN:-}" = 1 ] || fail "assim não há volta automática. Para continuar mesmo assim: NO_RETURN=1. O caminho de volta seria make restore."
    back=0
  fi
  free=$(df --output=avail -B1G "$(docker info -f '{{.DockerRootDir}}')" 2>/dev/null | tail -1 || true)
  if [ -n "$free" ] && [ "$free" -lt "$MIN_GB" ]; then fail "só há $free GB livres para o Docker; são precisos $MIN_GB."; fi

  if [ "$kind" = deploy ] && [ ! -f "$STATE/running" ]; then
    say "Conferindo a versão atual, $(label "$from")"
    if ! python3 tests/deploy/check.py; then
      [ "${FORCE:-}" = 1 ] || fail "a versão atual já não passa na conferência, então ela não serve de volta. Conserte antes, ou use FORCE=1."
      back=0
    fi
  fi
  apart "$kind" "$from" "$to" "$back"
}

REPO=${IMAGE_REPO:-$(env_value IMAGE_REPO)}
REPO=${REPO:-ghcr.io/ericdenser/governance-iot-platform}
case "${1:-}" in
  deploy) main deploy "${2:-}"; exit ;;
  rollback) main rollback; exit ;;
  --go) shift; if monitoring_on; then MONITORING=1; else MONITORING=0; fi; go "$@"; exit ;;
  *) echo "uso: $0 deploy [commit] | rollback" >&2; exit 2 ;;
esac
