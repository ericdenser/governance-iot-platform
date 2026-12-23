#!/usr/bin/env bash
# Known vulnerabilities in the libraries, and Dockerfile misconfigurations. BLOCK_ON_CRITICAL=1 fails on a fixable CRITICAL
set -euo pipefail
cd "$(dirname "$0")/../.."

if ! command -v trivy >/dev/null; then
  tmp=$(mktemp -d)
  curl -fsSL --retry 3 -o "$tmp/dl" https://github.com/aquasecurity/trivy/releases/download/v0.77.0/trivy_0.77.0_Linux-64bit.tar.gz
  echo "c9504e6ff8184b91e8e7266c84ad8538f76347f1e5488e07cb083855883cd9a6  $tmp/dl" | sha256sum -c --quiet
  tar xzf "$tmp/dl" -C "$tmp" trivy
  export PATH="$tmp:$PATH"
fi

# Only what is deployed
skip=(--skip-dirs perceptive-layer --skip-dirs brokers/broker-grpc
      --skip-dirs service-layer/agents/agent-json --skip-dirs service-layer/agents/agent-grpc)

echo "== Dockerfiles"
trivy config --quiet --severity HIGH,CRITICAL --exit-code 1 --ignorefile .trivyignore.yaml "${skip[@]}" .

echo "== libraries"
trivy fs --quiet --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --format json --output trivy.json "${skip[@]}" .
trivy convert --quiet --format sarif --output trivy.sarif trivy.json

table=$(jq -r '
  .Results[] | select(.Vulnerabilities) | .Target as $t | .Vulnerabilities | group_by(.PkgName)[]
  | [$t, .[0].PkgName, .[0].InstalledVersion,
     (map(select(.Severity == "CRITICAL")) | length), (map(select(.Severity == "HIGH")) | length),
     (map(.VulnerabilityID) | unique | join(" "))]
  | "| " + (map(tostring) | join(" | ")) + " |"' trivy.json)
critical=$(jq '[.Results[].Vulnerabilities[]? | select(.Severity == "CRITICAL")] | length' trivy.json)
{
  echo "### Libraries with a fix available: $critical CRITICAL"
  if [ -n "$table" ]; then
    printf '| Where | Library | Version | CRITICAL | HIGH | CVEs |\n|---|---|---|---|---|---|\n%s\n' "$table"
  fi
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"

if [ "$critical" -gt 0 ]; then
  echo "::warning title=Vulnerable libraries::$critical CRITICAL with a fix available, see the job summary"
  if [ "${BLOCK_ON_CRITICAL:-0}" = 1 ]; then exit 1; fi
fi
