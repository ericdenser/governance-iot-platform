#!/usr/bin/env bash
# Pushes our images, already loaded, to REPO with the commit as version. Needs REPO, SHA and docker login done
set -euo pipefail
cd "$(dirname "$0")/../.."

targets=()
for image in $(scripts/images.sh own); do
  tag=${image##*:}
  if [ "$tag" = local ]; then tag=${SHA::7}; fi
  target="$REPO/${image%:*}:$tag"
  # The broker keeps its own version: compiled once, published once
  if [ "$tag" != "${SHA::7}" ] && docker manifest inspect "$target" >/dev/null 2>&1; then echo "already there: $target"; continue; fi
  # Only labels on top of the image that was tested: where it came from
  docker build -q -t "$target" --label "org.opencontainers.image.source=https://github.com/${GITHUB_REPOSITORY:-}" \
    --label "org.opencontainers.image.revision=$SHA" - <<<"FROM $image" >/dev/null
  targets+=("$target")
done
for target in "${targets[@]}"; do docker push -q "$target"; done
{ echo "### Images published: version \`${SHA::7}\`"; echo "On the machine: \`git pull && make version VERSION=${SHA::7}\`"; } >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
