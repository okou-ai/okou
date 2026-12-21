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
probe() {
  printf 'x-vercel-protection-bypass: %s\n' "$VERCEL_AUTOMATION_BYPASS_SECRET" |
    curl --disable --fail --silent --show-error --max-time 10 --header @- "$expected$1"
}

# A new deployment may briefly serve the previous revision. Only poll reads.
for attempt in {1..15}; do
  if probe /health | jq -e '.status == "ok"' >/dev/null &&
    probe /api/build-info | jq -e --arg sha "$GITHUB_SHA" '.commitSha == $sha' >/dev/null; then
    echo "Verified API Worker $expected at $GITHUB_SHA"
    exit 0
  fi
  if (( attempt < 15 )); then sleep 2; fi
done

echo "::error::API Worker did not serve the expected healthy revision"
exit 1
