#!/usr/bin/env bash
# Writes to GITHUB_OUTPUT which services the change touches. BASE = commit to compare with, EVENT = event name
set -euo pipefail

JAVA=(
  application-layer/bff
  service-layer/agents/agent-mqtt
  service-layer/data-access
  service-layer/datalogger/datalogger
  service-layer/event-handler
  service-layer/governanceApi/governanceApi
)

all=0
# No base to compare with: manual run, new branch, or history rewritten
if [ "$EVENT" = workflow_dispatch ] || ! git cat-file -e "${BASE:-none}^{commit}" 2>/dev/null; then
  all=1
  files=
else
  files=$(git diff --name-only "$BASE...HEAD")
  if grep -q '^\.github/' <<<"$files"; then all=1; fi
fi

touched() { [ "$all" = 1 ] || grep -q "^$1/" <<<"$files"; }
flag() { if touched "$2"; then echo "$1=true"; else echo "$1=false"; fi; }

picked=()
for dir in "${JAVA[@]}"; do
  if touched "$dir"; then picked+=("$dir"); fi
done

{
  echo "java=$(jq -cn '$ARGS.positional' --args "${picked[@]}")"
  flag go service-layer/mqtt-auth
  flag spa application-layer/spa
  flag firmware perceptive-layer/mqtt_protobuff
} | tee -a "$GITHUB_OUTPUT"
