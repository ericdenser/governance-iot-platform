#!/usr/bin/env bash
# Chooses where the images come from and writes it to .env. Usage (through make): version.sh [commit|local]
# Without a commit, the newest published one at or before the current checkout
set -euo pipefail
cd "$(dirname "$0")/.."

REPO="${IMAGE_REPO:-ghcr.io/ericdenser/governance-iot-platform}"
version="${1:-}"
# Docker pulls with the proxy of its own service; the question below leaves from this command
HTTPS_PROXY="${HTTPS_PROXY:-$(scripts/secrets.sh get OUTBOUND_PROXY)}"
[ -z "$HTTPS_PROXY" ] || export HTTPS_PROXY

forget() {
  sed -i '/^IMAGE_REPO=/d; /^IMAGE_VERSION=/d' .env
  # What comes next must start on a line of its own
  [ -z "$(tail -c 1 .env)" ] || echo >> .env
}
if [ "$version" = local ]; then forget; echo "As imagens voltam a ser compiladas aqui."; exit 0; fi

if [ -z "$version" ]; then
  for c in $(git log -30 --format=%H); do
    if docker manifest inspect "$REPO/iot-spa:${c::7}" >/dev/null 2>&1; then version=${c::7}; break; fi
  done
  [ -n "$version" ] || { echo "Nenhum dos últimos 30 commits tem imagem em $REPO." >&2; exit 1; }
fi
[[ "$version" =~ ^[0-9a-f]{7,40}$ ]] || { echo "Versão é o commit, como em git log --oneline: '$version' não serve." >&2; exit 1; }
version=${version::7}
if ! git merge-base --is-ancestor "$version" HEAD 2>/dev/null; then
  echo "AVISO: $version não faz parte do código que está nesta pasta; compose e configurações podem não combinar." >&2
fi

# All of them, before anything changes: a version that is missing one leaves the .env as it was
echo "Baixando a versão $version..."
IMAGE_REPO="$REPO" IMAGE_VERSION="$version" scripts/images.sh own | xargs -P 3 -n 1 docker pull -q
forget
printf 'IMAGE_REPO=%s\nIMAGE_VERSION=%s\n' "$REPO" "$version" >> .env
echo "Versão em uso: $version"
