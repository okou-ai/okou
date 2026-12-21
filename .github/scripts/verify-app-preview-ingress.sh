#!/usr/bin/env bash
set -euo pipefail

# Run from any directory. GET the public gateway's sign-in document, requiring
# both gateway traversal and the uploaded artifact's identity. No credentials.
if (( $# != 2 )); then
  echo "usage: $0 <public-preview-url> <artifact-sha>" >&2
  exit 1
fi

preview_url="$1"
artifact_sha="$2"
if [[ ! "$artifact_sha" =~ ^[0-9a-f]{40}$ ]]; then
  echo "expected a full artifact SHA" >&2
  exit 1
fi

result=$(curl --fail --silent --show-error --max-time 10 \
  --header 'Sec-Fetch-Mode: navigate' \
  --header 'Sec-Fetch-Dest: document' \
  --output /dev/null \
  --write-out $'%{http_code}\n%header{x-vm0-preview-gateway}\n%header{x-okou-preview-build-sha}' \
  "${preview_url%/}/sign-in")
mapfile -t fields <<< "$result"
if [[ "${fields[0]:-}" != 200 || "${fields[1]:-}" != 1 || "${fields[2]:-}" != "$artifact_sha" ]]; then
  echo "::error::Public app preview did not serve the deployed artifact through the gateway" >&2
  exit 1
fi
echo "Public app preview serves artifact ${artifact_sha} through the gateway"
