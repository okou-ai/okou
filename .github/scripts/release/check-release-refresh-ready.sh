#!/usr/bin/env bash
set -euo pipefail

# Verify that no merged release pull request targeting TARGET_BRANCH still
# carries PENDING_LABEL before invoking release-please on workflow_dispatch.
#
# release-please only removes "autorelease: pending" after every GitHub release
# and tag for that merged PR succeeds. While a merged release PR remains
# untagged, release-please aborts silently with exit 0 after spending API quota.
# Failing fast here prevents silent no-op refreshes and races with
# release-please.yml tagging.
#
# Required environment:
#   GH_TOKEN           GitHub token for gh api reads
#   GITHUB_REPOSITORY  Target repository in owner/repo format
#
# Optional environment:
#   TARGET_BRANCH      Base branch to check (default: main)
#   PENDING_LABEL      Release pending label (default: autorelease: pending)
#
# Dependencies: gh, jq
# Exit status:
#   0  No untagged merged release PR blocks refreshing TARGET_BRANCH
#   1  One or more merged release PRs targeting TARGET_BRANCH still carry PENDING_LABEL, or API lookup failed
#   2  Missing or invalid required environment

require_env() {
  local name=$1
  if [ -z "${!name:-}" ]; then
    echo "missing required env: ${name}" >&2
    exit 2
  fi
}

require_env GH_TOKEN
require_env GITHUB_REPOSITORY

if [[ ! "$GITHUB_REPOSITORY" =~ ^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$ ]]; then
  echo "invalid GITHUB_REPOSITORY: ${GITHUB_REPOSITORY}" >&2
  exit 2
fi

TARGET_BRANCH="${TARGET_BRANCH:-main}"
PENDING_LABEL="${PENDING_LABEL:-autorelease: pending}"

issues_pages=$(
  gh api --method GET \
    "repos/${GITHUB_REPOSITORY}/issues" \
    -f state=closed \
    -f "labels=${PENDING_LABEL}" \
    -f per_page=100 \
    --paginate \
    --slurp
)

merged_candidates_output=$(
  jq -r '
    if type != "array" or any(.[]; type != "array") then
      error("expected paginated issue arrays")
    else
      [
        .[][]
        | select(
            (.pull_request | type) == "object"
            and (.pull_request.merged_at | type) == "string"
            and (.pull_request.merged_at | length) > 0
          )
        | .number
        | if type == "number" and floor == . and . > 0 then .
          else error("invalid pull request number")
          end
      ]
      | unique
      | .[]
    end
  ' <<<"$issues_pages"
)

blocking_prs=()
if [ -n "$merged_candidates_output" ]; then
  while IFS= read -r pr_number; do
    [ -n "$pr_number" ] || continue
    pr_json=$(gh api --method GET "repos/${GITHUB_REPOSITORY}/pulls/${pr_number}")
    blocking_ref=$(
      jq -r \
        --argjson expected_number "$pr_number" \
        --arg target_branch "$TARGET_BRANCH" \
        --arg pending_label "$PENDING_LABEL" '
          if type != "object" then
            error("expected pull request object")
          elif .number != $expected_number then
            error("pull request number mismatch")
          elif (.base | type) != "object" or (.base.ref | type) != "string" or (.base.ref | length) == 0 then
            error("pull request is missing base.ref")
          elif (.labels | type) != "array" then
            error("pull request is missing labels array")
          elif .base.ref == $target_branch
            and (.merged_at | type) == "string"
            and (.merged_at | length) > 0
            and any(.labels[]; (.name | type) == "string" and .name == $pending_label)
          then
            "#\(.number)" + (if (.html_url | type) == "string" and (.html_url | length) > 0 then " (\(.html_url))" else "" end)
          else
            empty
          end
        ' <<<"$pr_json"
    )
    if [ -n "$blocking_ref" ]; then
      blocking_prs+=("$blocking_ref")
    fi
  done <<<"$merged_candidates_output"
fi

if [ "${#blocking_prs[@]}" -gt 0 ]; then
  blocking_list=$(printf '%s, ' "${blocking_prs[@]}")
  blocking_list=${blocking_list%, }
  echo "::error::Cannot refresh release PR while merged ${TARGET_BRANCH} release PR(s) still carry '${PENDING_LABEL}': ${blocking_list}. Wait for release-please.yml to finish tagging." >&2
  exit 1
fi

echo "Release refresh ready: no untagged merged ${TARGET_BRANCH} release PRs carry '${PENDING_LABEL}'."
