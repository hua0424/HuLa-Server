#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
binding=$(docker compose -f docker-compose.dev.yml port nginx 8088)
edge="http://${binding/#0.0.0.0:/127.0.0.1:}"
origin=${V2_ORIGIN:-$edge}

header() {
    awk -v name="$1" 'tolower($1) == name ":" {sub(/\r$/, "", $2); print $2}' "$tmp/headers"
}

request() {
    curl -sS --max-time 5 -D "$tmp/headers" -o "$tmp/body" -w '%{http_code}' "$@"
}

probe() {
    local label=$1 url=$2 id=$3 status
    status=$(request -H "X-Request-Id: $id" "$url")
    [[ "$status" == 200 && "$(header x-request-id)" == "$id" ]]
    python3 -c 'import json, sys; assert json.load(sys.stdin) == {"status": "UP"}' <"$tmp/body"
    printf '%s %s 200 {"status":"UP"} requestId=%s instance=%s\n' \
        "$label" "${url#*://*/}" "$id" "$(header x-aichat-instance)"
}

# Use each replica's published HTTP port even when the internal port is overridden.
for service in replica-a replica-b; do
    published=$(docker compose -f docker-compose.dev.yml ps --format json "$service" |
        python3 -c 'import json, sys; print(json.load(sys.stdin)["Publishers"][0]["PublishedPort"])')
    for path in live ready; do
        probe "$service" "http://127.0.0.1:$published/health/$path" "smoke-$service-$path"
    done
done
for path in live ready; do
    probe nginx "$edge/health/$path" "smoke-nginx-$path"
done

# An unknown API path proves routing and the HTTP error contract independently of business endpoints.
for path in /api/v2 /api/v2/foundation-route-check; do
    id=smoke-api-route
    status=$(request -H "X-Request-Id: $id" -H "Host: ${origin#*://}" -H "Origin: $origin" "$edge$path")
    [[ "$status" == 404 && "$(header x-request-id)" == "$id" && "$(header x-aichat-instance)" =~ ^[ab]$ ]]
    python3 -c 'import json, sys; v=json.load(sys.stdin); assert v == {"requestId": sys.argv[1], "error": {"code": "NOT_FOUND", "message": "Not Found"}}' "$id" <"$tmp/body"
    printf '%s 404 requestId=%s instance=%s error=NOT_FOUND\n' "$path" "$id" "$(header x-aichat-instance)"
done

for route in chat plugin; do
    ws_exit=0
    # A healthy upgraded connection stays open. Inspect its header even if curl times out.
    curl --silent --http1.1 --max-time 2 --dump-header "$tmp/headers" --output /dev/null \
        -H "Host: ${origin#*://}" -H "Origin: $origin" -H "X-Request-Id: smoke-ws-$route" \
        -H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' \
        -H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' "$edge/ws/$route" || ws_exit=$?
    [[ "$ws_exit" == 0 || "$ws_exit" == 28 ]]
    [[ "$(awk 'NR == 1 {print $2}' "$tmp/headers")" == 101 ]]
    [[ "$(header sec-websocket-accept)" == 's3pPLMBiTxaQ9kYGzzhZRbK+xOo=' ]]
    [[ "$(header x-request-id)" == "smoke-ws-$route" ]]
    printf '/ws/%s 101 Upgrade requestId=smoke-ws-%s origin=%s\n' "$route" "$route" "$origin"
done
