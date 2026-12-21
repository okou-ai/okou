#!/usr/bin/env bash
# Read the Worker that serves production. Used by App rollback and KMS backup.
set -euo pipefail

fail() { echo "::error::$*" >&2; exit 1; }
uuid='^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
[[ "${CLOUDFLARE_ACCOUNT_ID:-}" =~ ^[0-9a-f]{32}$ ]] || fail "Invalid Cloudflare account ID."
[[ -n "${CLOUDFLARE_API_TOKEN:-}" ]] || fail "Missing Cloudflare API token."
base="https://api.cloudflare.com/client/v4/accounts/$CLOUDFLARE_ACCOUNT_ID/workers/scripts/okou-api-production"
cf_get() {
  printf 'Authorization: Bearer %s\n' "$CLOUDFLARE_API_TOKEN" |
    curl -fsS --connect-timeout 10 --max-time 30 --request GET --header @- "$base/$1" |
    jq -e 'select(.success == true) | .result'
}

deployment=$(cf_get deployments | jq -e '
  .deployments[0] | select((.versions | length) == 1 and .versions[0].percentage == 100)
') || fail "Cannot identify a single production API Worker at 100%."
deployment_id=$(jq -r '.id' <<< "$deployment")
version_id=$(jq -r '.versions[0].version_id' <<< "$deployment")
[[ "$deployment_id" =~ $uuid && "$version_id" =~ $uuid ]] || fail "Invalid API Worker deployment or version ID."
commit=$(cf_get "versions/$version_id" | jq -er --arg id "$version_id" '
  select(.id == $id) | .annotations["workers/tag"]
') || fail "Cannot resolve the API Worker release tag."
[[ "$commit" =~ ^[0-9a-f]{40}$ ]] || fail "Invalid API Worker release SHA."

# Verify the public hostname independently, without Cloudflare credentials.
curl -fsS --connect-timeout 10 --max-time 30 --request GET --header 'Cache-Control: no-cache' \
  https://api.okou.ai/api/build-info | jq -e --arg sha "$commit" '.commitSha == $sha' >/dev/null \
  || fail "Serving API does not match the Cloudflare deployment."
jq -cn --arg id "$deployment_id" --arg commit "$commit" '{id:$id, url:"api.okou.ai", commit:$commit}'
