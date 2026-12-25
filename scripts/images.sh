#!/usr/bin/env bash
# Lists the images the stack uses, from the compose files. Usage: images.sh own|infra|monitoring
set -euo pipefail
cd "$(dirname "$0")/.."

env_file=$(mktemp); trap 'rm -f "$env_file"' EXIT
# Only names are wanted: placeholders for the variables compose refuses to start without
sed -E 's/^([A-Z_]*(PASSWORD|SECRET|TOKEN|KEY))=$/\1=placeholder/; s/^# (MINIO_IMAGE|MC_IMAGE)=/\1=/' .env.example > "$env_file"
names() { for f in "$@"; do docker compose --env-file "$env_file" -f "$f" config --images; done | sort -u; }

mapfile -t services < <(git ls-files 'application-layer/*docker-compose.yml' 'service-layer/*docker-compose.yml' | grep -vE '/agent-(grpc|json)/')
case "${1:-}" in
  own) names docker-compose.yml "${services[@]}" | grep -E '(^|/)iot-' ;;
  infra) { names docker-compose.yml "${services[@]}" | grep -vE '(^|/)iot-'; sed -n 's/^MC_IMAGE=//p' "$env_file"; } ;;
  monitoring) names monitoring/docker-compose.yml ;;
  *) echo "usage: $0 own|infra|monitoring" >&2; exit 2 ;;
esac
