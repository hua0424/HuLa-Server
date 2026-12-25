#!/bin/sh
set -eu
export MC_CONFIG_DIR="$(mktemp -d)"
trap 'rm -rf "$MC_CONFIG_DIR"' EXIT
endpoint="${MINIO_ENDPOINT:-http://minio:9000}"
for attempt in $(seq 1 45); do
    if mc alias set v2 "$endpoint" "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null 2>&1; then
        break
    fi
    if [ "$attempt" -eq 45 ]; then
        echo "MinIO unavailable" >&2
        exit 1
    fi
    sleep 2
done

case "$AICHAT_STORAGE_BUCKET" in
    ''|*[!a-z0-9.-]*) echo "Invalid MinIO bucket name" >&2; exit 1 ;;
esac
bucket="$AICHAT_STORAGE_BUCKET"
cat > "$MC_CONFIG_DIR/policy.json" <<POLICY
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": ["s3:GetBucketLocation"],
      "Resource": ["arn:aws:s3:::$bucket"]
    },
    {
      "Effect": "Allow",
      "Action": ["s3:ListBucket"],
      "Resource": ["arn:aws:s3:::$bucket"],
      "Condition": {"StringEquals": {"s3:prefix": "attachments/"}}
    },
    {
      "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:AbortMultipartUpload"],
      "Resource": [
        "arn:aws:s3:::$bucket/staging/*",
        "arn:aws:s3:::$bucket/attachments/*",
        "arn:aws:s3:::$bucket/avatars/*"
      ]
    }
  ]
}
POLICY

# MinIO ILM enforces staging/ 1-day object expiry; MinIO handles incomplete multipart cleanup
# via api stale_uploads_expiry=24h (below), while Cloud S3/OSS uses AbortIncompleteMultipartUpload=1d.
cat > "$MC_CONFIG_DIR/lifecycle.json" <<'LIFECYCLE'
{
  "Rules": [
    {
      "ID": "expire-staging-1d",
      "Status": "Enabled",
      "Filter": {
        "Prefix": "staging/"
      },
      "Expiration": {
        "Days": 1
      }
    }
  ]
}
LIFECYCLE

cors_origins="${AICHAT_STORAGE_CORS_ORIGINS:-*}"
if ! (
    mc mb --ignore-existing "v2/$bucket" &&
    mc admin policy create v2 aichat-v2-objects "$MC_CONFIG_DIR/policy.json" &&
    mc admin user add v2 "$AICHAT_STORAGE_ACCESS_KEY" "$AICHAT_STORAGE_SECRET_KEY" &&
    mc ilm rule import "v2/$bucket" < "$MC_CONFIG_DIR/lifecycle.json" &&
    mc admin config set v2 api "cors_allow_origin=$cors_origins" stale_uploads_expiry=24h
) >/dev/null 2>&1; then
    echo "MinIO bucket, policy, lifecycle, CORS or user initialization failed" >&2
    exit 1
fi
if ! mc admin policy attach v2 aichat-v2-objects --user "$AICHAT_STORAGE_ACCESS_KEY" >/dev/null 2>&1; then
    # An existing attachment is expected when bringing the same dev volume up again.
    attached=$(mc admin policy entities v2 --user "$AICHAT_STORAGE_ACCESS_KEY" --json 2>/dev/null || true)
    case "$attached" in
        *'"aichat-v2-objects"'*) ;;
        *) echo "MinIO policy attachment failed" >&2; exit 1 ;;
    esac
fi
echo "MinIO private bucket, policy, CORS and staging lifecycle ready"
