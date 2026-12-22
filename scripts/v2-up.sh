#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
docker compose -f docker-compose.dev.yml up -d --wait --wait-timeout 180 "$@"
scripts/v2-check.sh
docker compose -f docker-compose.dev.yml images replica-a replica-b
