#!/usr/bin/env bash
# Lints what no compiler sees: workflows, shell scripts, Dockerfiles and compose files
set -euo pipefail
cd "$(dirname "$0")/../.."

BIN="${LINT_BIN:-$(mktemp -d)}"
# fetch <url> <sha256> <file inside the archive, or - when the download is the binary> <name>
fetch() {
  [ -x "$BIN/$4" ] && return
  local tmp; tmp=$(mktemp -d)
  curl -fsSL --retry 3 -o "$tmp/dl" "$1"
  echo "$2  $tmp/dl" | sha256sum -c --quiet
  if [ "$3" = - ]; then mv "$tmp/dl" "$BIN/$4"; else tar xf "$tmp/dl" -C "$tmp" "$3"; mv "$tmp/$3" "$BIN/$4"; fi
  chmod +x "$BIN/$4"
}
GH=https://github.com
fetch $GH/rhysd/actionlint/releases/download/v1.7.12/actionlint_1.7.12_linux_amd64.tar.gz \
  8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8 actionlint actionlint
fetch $GH/koalaman/shellcheck/releases/download/v0.12.0/shellcheck-v0.12.0.linux.x86_64.tar.xz \
  28827970d4166f58329182a0593f506ea54b40e34f18414ff43392baff9dc754 shellcheck-v0.12.0/shellcheck shellcheck
fetch $GH/hadolint/hadolint/releases/download/v2.17.0/hadolint-linux-x86_64 \
  f6b18723466c74b16396a3d9a7018a7822592978a7246ddb6f4e2de1357706b3 - hadolint
fetch $GH/zizmorcore/zizmor/releases/download/v1.33.1/zizmor-x86_64-unknown-linux-gnu.tar.gz \
  3e6a301c7a820a2501915f5a9de8c0486da82bdec7965f068477538a98743d43 zizmor zizmor
export PATH="$BIN:$PATH"

rc=0
run() { echo "== $1"; shift; "$@" || rc=1; }

mapfile -t scripts < <(git ls-files '*.sh' update-address | grep -v '^perceptive-layer/\(grpc\|json\)/')
# The images we ship; the legacy prototypes and dev containers are left out
mapfile -t dockerfiles < <(git ls-files '*Dockerfile' | grep -E '^(application|service)-layer/')
mapfile -t composes < <(git ls-files '*docker-compose.yml' | grep -vE '^brokers/|/agent-(grpc|json)/')

run "actionlint (workflows)" actionlint
run "zizmor (workflow security)" zizmor --offline --no-progress .github/workflows
run "shellcheck" shellcheck --severity=warning "${scripts[@]}"
# DL3064: the proxy build args are used only in the builder stage; DL3018: apk versions leave the mirror within weeks
run "hadolint (Dockerfiles)" hadolint --failure-threshold warning --ignore DL3064 --ignore DL3018 "${dockerfiles[@]}"

# Placeholders for the variables compose refuses to start without
env_file=$(mktemp)
sed -E 's/^(HOST_IP)=.*/\1=127.0.0.1/; s/^([A-Z_]*(PASSWORD|SECRET|TOKEN|KEY))=$/\1=lint-placeholder/' .env.example > "$env_file"
compose_ok() {
  for f in "${composes[@]}"; do
    docker compose --env-file "$env_file" -f "$f" config --quiet || { echo "$f"; return 1; }
  done
}
run "docker compose config" compose_ok
exit $rc
