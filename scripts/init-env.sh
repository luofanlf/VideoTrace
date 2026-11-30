#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -f .env ]]; then exit 0; fi
umask 077
set -o noclobber
{
  for key in VT_DB_PASSWORD VT_MYSQL_ROOT_PASSWORD VT_REDIS_PASSWORD VT_MINIO_PASSWORD; do
    printf '%s=%s\n' "$key" "$(openssl rand -hex 24)"
  done
  if docker image inspect dovideo-local/minio:RELEASE.2025-09-07T16-13-09Z >/dev/null 2>&1; then
    echo 'VT_MINIO_IMAGE=dovideo-local/minio:RELEASE.2025-09-07T16-13-09Z'
  fi
} > .env
