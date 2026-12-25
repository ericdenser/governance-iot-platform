#!/usr/bin/env bash
# Known vulnerabilities in the given images, in the job summary. BLOCK_ON_CRITICAL=1 fails on a fixable CRITICAL
# Usage: trivy-images.sh <title> <image>...
set -euo pipefail

if ! command -v trivy >/dev/null; then
  tmp=$(mktemp -d)
  curl -fsSL --retry 3 -o "$tmp/dl" https://github.com/aquasecurity/trivy/releases/download/v0.77.0/trivy_0.77.0_Linux-64bit.tar.gz
  echo "c9504e6ff8184b91e8e7266c84ad8538f76347f1e5488e07cb083855883cd9a6  $tmp/dl" | sha256sum -c --quiet
  tar xzf "$tmp/dl" -C "$tmp" trivy
  export PATH="$tmp:$PATH"
fi

title=$1; shift
summary="${GITHUB_STEP_SUMMARY:-/dev/null}"
printf '### %s: vulnerabilities with a fix available\n| Image | CRITICAL | HIGH | CRITICAL ones |\n|---|---|---|---|\n' "$title" | tee -a "$summary"
total=0
for image in "$@"; do
  json=$(trivy image --quiet --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --format json "$image")
  row=$(jq -r --arg i "$image" '[.Results[]?.Vulnerabilities[]?] as $v | ($v | map(select(.Severity == "CRITICAL"))) as $c
    | "| \($i) | \($c | length) | \(($v | length) - ($c | length)) | \($c | map("\(.PkgName) \(.VulnerabilityID)") | unique | join(", ")) |"' <<<"$json")
  echo "$row" | tee -a "$summary"
  total=$((total + $(jq '[.Results[]?.Vulnerabilities[]? | select(.Severity == "CRITICAL")] | length' <<<"$json")))
done
if [ "$total" -gt 0 ]; then
  if [ "${BLOCK_ON_CRITICAL:-0}" = 1 ]; then echo "::error title=$title::$total CRITICAL with a fix available"; exit 1; fi
  echo "::warning title=$title::$total CRITICAL with a fix available, see the job summary"
fi
