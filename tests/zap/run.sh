#!/usr/bin/env bash
# Runs the OWASP ZAP plan against a running stack. Usage: tests/zap/run.sh <variables from e2e.py --zap-session> <output dir>
# Fails on a High alert, and when the scan did not run logged in (it would only see the public shell)
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
vars=$1; out=$2
mkdir -p "$out"; chmod 777 "$out"
out=$(cd "$out" && pwd)

# ZAP only replaces variables inside URLs, not in the session cookie: the plan is written with the values
set -a
# shellcheck disable=SC1090
source "$vars"
set +a
plan=$(mktemp)
trap 'rm -f "$plan"' EXIT
# shellcheck disable=SC2016
envsubst '$ZAP_FRONT $ZAP_SESSION $ZAP_DEVICE $ZAP_GROUP' < "$here/plan.yaml" > "$plan"
chmod 644 "$plan"

rc=0
# Its own proxy port: the default 8080 is Keycloak's
docker run --rm --network host -v "$plan:/zap/wrk/plan.yaml:ro" -v "$out:/zap/wrk/out" \
  zaproxy/zap-stable:2.17.1 zap.sh -cmd -port 18090 -autorun /zap/wrk/plan.yaml > "$out/zap.log" 2>&1 || rc=$?
grep -vE '^\[|^Add-on' "$out/zap.log" | tail -40

if [ ! -s "$out/zap.json" ]; then echo "ZAP did not finish the plan"; exit 1; fi
if grep -q 'Difference in response code' "$out/zap.log"; then
  echo "ZAP was not logged in, or a route changed: see the lines above"
  exit 1
fi
{
  echo '### OWASP ZAP, logged in as a farm user'
  echo '| Risk (confidence) | Alert | URLs |'
  echo '|---|---|---|'
  jq -r '.site[].alerts[] | "| \(.riskdesc) | \(.name) | \(.count) |"' "$out/zap.json"
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"

# 1 = High alerts or a broken plan, 2 = Medium alerts, which are reported only
if [ "$rc" = 2 ]; then echo "::warning title=OWASP ZAP::Medium alerts, see the job summary"; rc=0; fi
exit "$rc"
