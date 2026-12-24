#!/usr/bin/env bash
set -euo pipefail

SOURCE_REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
CHECK_READY="${SOURCE_REPO_ROOT}/.github/scripts/release/check-release-refresh-ready.sh"
TEST_ROOT="$(mktemp -d)"
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

assert_contains() {
  local text=$1 expected=$2
  grep -Fq -- "$expected" <<<"$text" ||
    fail "expected output to contain '${expected}', got: ${text}"
}

FAKE_BIN="${TEST_ROOT}/bin"
GH_LOG="${TEST_ROOT}/gh.log"
mkdir -p "$FAKE_BIN"

cat >"${FAKE_BIN}/gh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

printf '%s\n' "$*" >>"$MOCK_GH_LOG"

case "${1:-} ${2:-} ${3:-} ${4:-}" in
  "api --method GET repos/okou-ai/okou/issues")
    if [ "${MOCK_ISSUES_FAIL:-false}" = true ]; then
      echo "gh: API rate limit exceeded (HTTP 403)" >&2
      exit 1
    fi
    printf '%s\n' "${MOCK_ISSUES_PAGES:-[[]]}"
    ;;
  "api --method GET repos/okou-ai/okou/pulls/"*)
    pr_num="${4##*/}"
    if [ "${MOCK_PR_FAIL:-false}" = true ]; then
      echo "gh: internal server error (HTTP 500)" >&2
      exit 1
    fi
    var_name="MOCK_PR_${pr_num}"
    if [ -z "${!var_name:-}" ]; then
      echo "unexpected pull lookup for #${pr_num}" >&2
      exit 1
    fi
    printf '%s\n' "${!var_name}"
    ;;
  *)
    echo "unexpected gh invocation: $*" >&2
    exit 1
    ;;
esac
SH
chmod +x "${FAKE_BIN}/gh"

run_check() {
  (
    GH_TOKEN=test \
      GITHUB_REPOSITORY="${MOCK_REPO:-okou-ai/okou}" \
      MOCK_GH_LOG="$GH_LOG" \
      PATH="${FAKE_BIN}:$PATH" \
      bash "$CHECK_READY"
  )
}

# 1. Empty result and closed-unmerged pending PRs/non-PR issues are ready with 1 API call.
: >"$GH_LOG"
output=$(
  MOCK_ISSUES_PAGES='[[{"number":58222,"pull_request":{"merged_at":null}},{"number":12345}]]' \
    run_check 2>&1
) || fail "closed-unmerged PRs and plain issues must not block refresh: ${output}"
assert_contains "$output" "Release refresh ready"
[ "$(wc -l <"$GH_LOG" | tr -d ' ')" = 1 ] ||
  fail "ready path without merged candidates should issue only one gh api call"

# 2. A merged release PR targeting main on a later page with autorelease: pending fails closed.
: >"$GH_LOG"
if output=$(
  MOCK_ISSUES_PAGES='[[{"number":58222,"pull_request":{"merged_at":null}}],[{"number":59359,"pull_request":{"merged_at":"2026-12-24T15:05:34Z"}}]]' \
    MOCK_PR_59359='{"number":59359,"html_url":"https://github.com/okou-ai/okou/pull/59359","base":{"ref":"main"},"merged_at":"2026-12-24T15:05:34Z","labels":[{"name":"autorelease: pending"}]}' \
    run_check 2>&1
); then
  fail "an untagged merged release PR targeting main must fail readiness"
fi
assert_contains "$output" "#59359 (https://github.com/okou-ai/okou/pull/59359)"
assert_contains "$output" "Wait for release-please.yml to finish tagging."

# 3. A merged PR targeting a non-main branch or whose pending label cleared before re-read is allowed.
: >"$GH_LOG"
output=$(
  MOCK_ISSUES_PAGES='[[{"number":59360,"pull_request":{"merged_at":"2026-12-24T15:05:34Z"}},{"number":59361,"pull_request":{"merged_at":"2026-12-24T15:06:00Z"}}]]' \
    MOCK_PR_59360='{"number":59360,"html_url":"https://github.com/okou-ai/okou/pull/59360","base":{"ref":"release-v1"},"merged_at":"2026-12-24T15:05:34Z","labels":[{"name":"autorelease: pending"}]}' \
    MOCK_PR_59361='{"number":59361,"html_url":"https://github.com/okou-ai/okou/pull/59361","base":{"ref":"main"},"merged_at":"2026-12-24T15:06:00Z","labels":[{"name":"autorelease: tagged"}]}' \
    run_check 2>&1
) || fail "non-main merged PRs and already-tagged PRs must not block refresh: ${output}"
assert_contains "$output" "Release refresh ready"

# 4. API failures and malformed responses fail closed.
: >"$GH_LOG"
if MOCK_ISSUES_FAIL=true run_check >/dev/null 2>&1; then
  fail "issues lookup failure must fail closed"
fi
if MOCK_ISSUES_PAGES='[{"message":"Bad credentials"}]' run_check >/dev/null 2>&1; then
  fail "malformed issues response must fail closed"
fi
if MOCK_ISSUES_PAGES='[[{"number":59359,"pull_request":{"merged_at":"2026-12-24T15:05:34Z"}}]]' \
  MOCK_PR_FAIL=true run_check >/dev/null 2>&1; then
  fail "pull lookup failure must fail closed"
fi
if MOCK_REPO='invalid/repo/extra' run_check >/dev/null 2>&1; then
  fail "invalid GITHUB_REPOSITORY must be rejected"
fi

echo "check-release-refresh-ready-test: ok"
