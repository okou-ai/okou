#!/usr/bin/env bash
set -euo pipefail

# Upload the local build archive and manifest without committing ready.json.
# The caller commits ready.json only after both this upload and shared asset
# publication succeed.
r2_endpoint=${1:?R2 endpoint is required}
if [[ ! "${ARTIFACT_PREFIX:?artifact prefix is required}" =~ ^okou-app/[0-9a-f]{40}$ ]]; then
  echo "Expected a commit-scoped App artifact prefix" >&2
  exit 1
fi
artifact_uri="s3://${R2_BUCKET_NAME:?R2 bucket is required}/${ARTIFACT_PREFIX}"
cache_control="public, max-age=31536000, immutable"

archive_path="$(mktemp)"
trap 'rm -f "$archive_path"' EXIT

aws s3 rm "$artifact_uri/" \
  --endpoint-url "$r2_endpoint" \
  --recursive

# A single archive keeps readers to one request instead of one per
# file, which is where R2 kept breaking the transfer mid-stream.
tar -czf "$archive_path" -C turbo/apps/platform/dist .

aws s3api put-object \
  --endpoint-url "$r2_endpoint" \
  --bucket "$R2_BUCKET_NAME" \
  --key "${ARTIFACT_PREFIX}/dist.tar.gz" \
  --body "$archive_path" \
  --content-type application/gzip \
  --cache-control "$cache_control"

aws s3api put-object \
  --endpoint-url "$r2_endpoint" \
  --bucket "$R2_BUCKET_NAME" \
  --key "${ARTIFACT_PREFIX}/manifest.json" \
  --body /tmp/okou-app-manifest.json \
  --content-type application/json \
  --cache-control "$cache_control"

echo "Artifact uploaded (pending ready.json): ${artifact_uri}/"
