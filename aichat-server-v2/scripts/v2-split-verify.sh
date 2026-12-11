#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
binding=$(docker compose -f docker-compose.dev.yml port nginx 8088)
edge="http://${binding/#0.0.0.0:/127.0.0.1:}"
declare -A seen=()
for (( i=0; i<12; i++ )); do
    status=$(curl -sS --max-time 3 -D "$tmp/headers" -o "$tmp/body" -w '%{http_code}' \
        "$edge/health/live")
    [[ "$status" == 200 ]]
    python3 -c 'import json, sys; assert json.load(sys.stdin) == {"status": "UP"}' <"$tmp/body"
    instance=$(awk 'tolower($1) == "x-aichat-instance:" {sub(/\r$/, "", $2); print $2}' "$tmp/headers")
    [[ "$instance" =~ ^[ab]$ ]]
    seen[$instance]=$(( ${seen[$instance]:-0} + 1 ))
done
printf 'Successful /health/live responses: replica-a=%s replica-b=%s\n' "${seen[a]:-0}" "${seen[b]:-0}"
[[ ${seen[a]:-0} -gt 0 && ${seen[b]:-0} -gt 0 ]]
