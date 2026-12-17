#!/usr/bin/env bash
# Build and push the official upstream iroh-relay Container image to
# Cloudflare's managed Container registry for preview/staging/production deploys.
#
# Required environment:
#   CLOUDFLARE_API_TOKEN       Cloudflare API token with Containers/Workers Write
#   CLOUDFLARE_ACCOUNT_ID      32-char lowercase hex Cloudflare account ID
#   GITHUB_SHA                 Commit SHA used to tag the built image
set -euo pipefail

: "${CLOUDFLARE_API_TOKEN:?CF_API_WORKER_DEPLOY_API_TOKEN secret is required}"
: "${CLOUDFLARE_ACCOUNT_ID:?CF_ACCOUNT_ID variable is required}"
: "${GITHUB_SHA:?GITHUB_SHA is required}"

if [[ ! "$CLOUDFLARE_ACCOUNT_ID" =~ ^[a-f0-9]{32}$ ]]; then
  echo "CLOUDFLARE_ACCOUNT_ID must be a 32-character lowercase hex ID" >&2
  exit 2
fi

if [[ ! "$GITHUB_SHA" =~ ^[0-9a-f]{12,40}$ ]]; then
  echo "GITHUB_SHA must be a lowercase hex commit SHA" >&2
  exit 2
fi

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
short_sha="${GITHUB_SHA:0:12}"
image_tag="okou-iroh-relay:${short_sha}"
image_uri="registry.cloudflare.com/${CLOUDFLARE_ACCOUNT_ID}/${image_tag}"

cd "$repo_root/turbo"
pnpm --filter @okouai/pipe-worker exec wrangler containers build . \
  --tag "$image_tag" \
  --push

if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
  echo "image-uri=${image_uri}" >> "$GITHUB_OUTPUT"
fi
echo "Pushed iroh-relay Container image: ${image_uri}"
