#!/usr/bin/env bash
set -euo pipefail

# Send the API's preview credential only to this job's exact Worker.
expected="$(node -p 'require("./.github/scripts/api-worker-preview.cjs").previewOrigin(process.env.JOB_REF)')"
if [[ "$API_PREVIEW_URL" != "$expected" || "$WORKER_URL" != "$expected" ||
      ! "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ || "$WORKER_SOURCE_SHA" != "$GITHUB_SHA" ]]; then
  echo "::error::API Worker deployment does not match the expected preview or source"
  exit 1
fi

: "${VERCEL_AUTOMATION_BYPASS_SECRET:?Preview automation credential is required}"

# Deployment can complete before the Worker serves the new revision.
attempts=15
for ((attempt = 1; attempt <= attempts; attempt++)); do
  if served_sha=$(printf 'x-vercel-protection-bypass: %s\n' "$VERCEL_AUTOMATION_BYPASS_SECRET" |
    curl --disable --fail --silent --show-error --max-time 10 --header @- "$expected/api/build-info" |
    jq -ers 'select(length == 1) | .[0].commitSha | strings | select(test("^[0-9a-f]{40}\\z"))' 2>/dev/null); then
    if [[ "$served_sha" == "$GITHUB_SHA" ]]; then
      echo "Verified API Worker $expected at $GITHUB_SHA"
      exit 0
    fi
    reason="served $served_sha"
  else
    reason="no valid build SHA"
  fi
  echo "API preview attempt $attempt/$attempts: $reason" >&2
  if (( attempt < attempts )); then sleep 2; fi
done

echo "::error::API Worker did not serve the expected revision"
exit 1
