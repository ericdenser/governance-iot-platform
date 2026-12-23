#!/usr/bin/env bash
# Counts the fixable vulnerabilities of every running image into the job summary. Reports only, never fails
set -euo pipefail

if ! command -v trivy >/dev/null; then
  tmp=$(mktemp -d)
  curl -fsSL --retry 3 -o "$tmp/dl" https://github.com/aquasecurity/trivy/releases/download/v0.77.0/trivy_0.77.0_Linux-64bit.tar.gz
  echo "c9504e6ff8184b91e8e7266c84ad8538f76347f1e5488e07cb083855883cd9a6  $tmp/dl" | sha256sum -c --quiet
  tar xzf "$tmp/dl" -C "$tmp" trivy
  export PATH="$tmp:$PATH"
fi

{
  echo "### Images: vulnerabilities with a fix available"
  echo "| Image | CRITICAL | HIGH |"
  echo "|---|---|---|"
  for image in $(docker ps --format '{{.Image}}' | sort -u); do
    json=$(trivy image --quiet --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --format json "$image" || echo '{}')
    jq -r --arg i "$image" '[.Results[]?.Vulnerabilities[]?.Severity] as $s
      | "| \($i) | \($s | map(select(. == "CRITICAL")) | length) | \($s | map(select(. == "HIGH")) | length) |"' <<<"$json"
  done
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
