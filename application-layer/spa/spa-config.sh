#!/bin/sh
# Writes the site with the path and the map key of this installation. From the original copy, so a restart can change them
set -eu

base="${SPA_BASE_PATH:-/}"
key="${CARTO_API_KEY:-}"
case "$base" in
  /) ;;
  /*/) ;;
  *) echo "ERRO: SPA_BASE_PATH precisa começar e terminar com / (ex.: /governance/)" >&2; exit 1 ;;
esac
case "$base$key" in
  *[!A-Za-z0-9/._~-]*) echo "ERRO: SPA_BASE_PATH ou CARTO_API_KEY com caractere inválido" >&2; exit 1 ;;
esac

html=/usr/share/nginx/html
rm -rf "${html:?}"/*
cp -R /usr/share/spa/. "$html"
find "$html" -type f \( -name '*.html' -o -name '*.js' -o -name '*.css' \) \
  -exec sed -i "s|/__SPA_BASE_PATH__/|$base|g; s|__CARTO_API_KEY__|$key|g" {} +
