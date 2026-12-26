#!/usr/bin/env bash
# The bucket and the access key of the services, a key that only reaches the objects of that bucket. Idempotent.
# Usage (through make): init_minio.sh            creates what is missing and applies the policy
#                       init_minio.sh new-key    another key, saved in secrets/; the old one still works
#                       init_minio.sh prune      removes the older keys made by this script
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/load-env.sh
: "${MINIO_ROOT_USER:?}" "${MINIO_ROOT_PASSWORD:?}" "${MINIO_ACCESS_KEY:?}" "${MINIO_SECRET_KEY:?}" "${MINIO_BUCKET:?}"

MC_IMAGE="${MC_IMAGE:-minio/mc:RELEASE.2025-04-16T18-13-26Z}"

# Runs $1 in a container that shares the network of MinIO. The passwords go in by stdin: neither docker inspect nor the
# list of processes of the machine shows them, and nothing that mc answers about a key is printed
mc() {
  printf '%s\n' "$MINIO_ROOT_PASSWORD" "$MINIO_ACCESS_KEY" "$MINIO_SECRET_KEY" \
    | docker run --rm -i --network "container:${MINIO_CONTAINER_NAME:-iot-minio}" --entrypoint /bin/sh \
      -e ROOT_USER="$MINIO_ROOT_USER" -e BUCKET="$MINIO_BUCKET" "$MC_IMAGE" -c "
        set -eu; read -r ROOT_PASSWORD; read -r ACCESS_KEY; read -r SECRET_KEY
        mc alias set local http://localhost:9000 \"\$ROOT_USER\" \"\$ROOT_PASSWORD\" >/dev/null
        $1"
}

# What the govApi and the backup do: list, read, write and delete the objects of the bucket. No administration
APPLY='
  mc mb --ignore-existing "local/$BUCKET" >/dev/null
  cat > /tmp/policy.json <<POLICY
{"Version": "2012-10-17", "Statement": [
  {"Effect": "Allow", "Action": ["s3:ListBucket", "s3:GetBucketLocation"], "Resource": ["arn:aws:s3:::$BUCKET"]},
  {"Effect": "Allow", "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:AbortMultipartUpload"],
   "Resource": ["arn:aws:s3:::$BUCKET/*"]}]}
POLICY
  if mc admin user svcacct info local "$ACCESS_KEY" >/dev/null 2>&1; then
    mc admin user svcacct edit local "$ACCESS_KEY" --policy /tmp/policy.json >/dev/null
  else
    mc admin user svcacct add local "$ROOT_USER" --access-key "$ACCESS_KEY" --secret-key "$SECRET_KEY" \
      --policy /tmp/policy.json >/dev/null
  fi'

case "${1:-}" in
  "")
    mc "$APPLY"
    echo "OK bucket $MINIO_BUCKET e chave dos serviços, só com acesso a ele" ;;
  new-key)
    MINIO_ACCESS_KEY="gov$(openssl rand -hex 8)"; MINIO_SECRET_KEY="$(openssl rand -hex 16)"
    mc "$APPLY"
    printf %s "$MINIO_ACCESS_KEY" | scripts/secrets.sh set MINIO_ACCESS_KEY
    printf %s "$MINIO_SECRET_KEY" | scripts/secrets.sh set MINIO_SECRET_KEY
    echo "OK chave nova gravada em secrets/" ;;
  prune)
    # Only the names that secrets.sh and new-key give; any other key belongs to somebody else
    keys=$(mc 'mc admin user svcacct ls local "$ROOT_USER" --json' | grep -oE '"accessKey": ?"gov[0-9a-f]{16}"' | cut -d'"' -f4 || true)
    removed=0
    for key in $keys; do
      [ "$key" != "$MINIO_ACCESS_KEY" ] || continue
      mc "mc admin user svcacct rm local $key >/dev/null"
      removed=$((removed + 1))
    done
    echo "OK $removed chave(s) antiga(s) apagada(s)" ;;
  *) echo "Uso: init_minio.sh [new-key|prune]" >&2; exit 1 ;;
esac
