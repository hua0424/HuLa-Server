#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
docker compose -f docker-compose.dev.yml run --rm --no-deps -T --entrypoint /bin/sh minio-init -s <<'SH'
set -eu
export MC_CONFIG_DIR="$(mktemp -d)"
trap 'rm -rf "$MC_CONFIG_DIR"' EXIT
mc alias set app http://minio:9000 "$AICHAT_STORAGE_ACCESS_KEY" "$AICHAT_STORAGE_SECRET_KEY" >/dev/null 2>&1
mc alias set anonymous http://minio:9000 "" "" >/dev/null 2>&1

assert_denied() {
    if "$@" >"$MC_CONFIG_DIR/denied.json" 2>&1; then
        echo "Expected a MinIO access refusal" >&2
        exit 1
    fi
    case "$(cat "$MC_CONFIG_DIR/denied.json")" in
        *AccessDenied*|*"Access Denied"*|*"access denied"*|*"Insufficient permissions to access this path"*) ;;
        *) echo "Expected MinIO AccessDenied" >&2; exit 1 ;;
    esac
}

id="$(cat /proc/sys/kernel/random/uuid)"
key="app/$AICHAT_STORAGE_BUCKET/attachments/$id"
trap 'mc rm "$key" >/dev/null 2>&1 || :; rm -rf "$MC_CONFIG_DIR"' EXIT
printf 'policy smoke' | mc pipe "$key" >/dev/null
test "$(mc cat "$key")" = 'policy smoke'
printf 'out of scope' | assert_denied mc --json pipe "app/$AICHAT_STORAGE_BUCKET/outside/$id"
assert_denied mc --json cat "anonymous/$AICHAT_STORAGE_BUCKET/attachments/$id"
mc rm "$key" >/dev/null
echo "Allowed application prefix write/read/delete, denied app write outside allowed prefixes and anonymous read of an existing private object"
SH
