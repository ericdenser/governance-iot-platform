#!/usr/bin/env bash
# Waits until CI and Security of this commit are over; anything but success fails. Needs GH_TOKEN and SHA
set -euo pipefail

for workflow in ci.yml security.yml; do
  state=
  for _ in $(seq 120); do
    state=$(gh run list --repo "$GITHUB_REPOSITORY" --workflow "$workflow" --commit "$SHA" --limit 1 \
      --json status,conclusion --jq '.[0] | "\(.status) \(.conclusion)"' || true)
    case "$state" in completed\ *) break ;; esac
    sleep 15
  done
  echo "$workflow: ${state:-not found}"
  if [ "$state" != "completed success" ]; then
    echo "::error title=Images not published::$workflow of this commit is not green ($state)"
    exit 1
  fi
done
