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

# The public alias can still serve the previous artifact after upload.
attempts=30
for ((attempt = 1; attempt <= attempts; attempt++)); do
  if result=$(curl --disable --silent --show-error --max-time 10 \
    --header 'Sec-Fetch-Mode: navigate' \
    --header 'Sec-Fetch-Dest: document' \
    --output /dev/null \
    --write-out $'%{http_code}\n%header{x-vm0-preview-gateway}\n%header{x-okou-preview-build-sha}' \
    "${preview_url%/}/sign-in"); then
    mapfile -t fields <<< "$result"
    if [[ "${fields[0]}" != 200 ]]; then
      reason="HTTP ${fields[0]}"
    elif [[ "${fields[1]:-}" != 1 ]]; then
      reason="missing or invalid gateway marker"
    elif [[ "${fields[2]:-}" == "$artifact_sha" ]]; then
      echo "Public app preview serves artifact $artifact_sha through the gateway"
      exit 0
    elif [[ "${fields[2]:-}" =~ ^[0-9a-f]{40}$ ]]; then
      reason="served ${fields[2]}"
    else
      reason="missing or invalid build SHA"
    fi
  else
    reason="request failed"
  fi
  echo "App preview attempt $attempt/$attempts: $reason" >&2
  if (( attempt < attempts )); then sleep 2; fi
done

echo "::error::Public app preview did not serve the deployed artifact through the gateway" >&2
exit 1
