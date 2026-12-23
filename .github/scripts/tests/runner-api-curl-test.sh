#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
runner_chat_helper="${repo_root}/e2e/helpers/runner-chat.bash"
# shellcheck source=e2e/helpers/runner-chat.bash
source "$runner_chat_helper"

tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT
stdout_file="${tmp_dir}/stdout"
stderr_file="${tmp_dir}/stderr"
expected_file="${tmp_dir}/expected"
attempts_file="${tmp_dir}/curl-attempts"
printf '0' >"$attempts_file"

fail() {
    echo "FAIL: $1" >&2
    exit 1
}

assert_status() {
    local expected_status="$1"
    if [[ "$request_status" -ne "$expected_status" ]]; then
        fail "expected status ${expected_status}, got ${request_status}"
    fi
}

assert_file_equals() {
    local expected="$1"
    local actual_file="$2"
    printf '%s' "$expected" >"$expected_file"
    diff -u "$expected_file" "$actual_file" || fail "unexpected output in ${actual_file}"
}

assert_file_excludes() {
    local actual_file="$1"
    local sensitive_value="$2"
    if grep -Fq "$sensitive_value" "$actual_file"; then
        fail "sensitive value appeared in ${actual_file}"
    fi
}

# The mocked curl runs inside a command substitution, so its attempt counter
# lives in a file rather than a shell variable.
reset_curl_attempts() {
    printf '0' >"$attempts_file"
}

record_curl_attempt() {
    local attempts
    attempts="$(<"$attempts_file")"
    attempts=$((attempts + 1))
    printf '%s' "$attempts" >"$attempts_file"
    printf '%s' "$attempts"
}

assert_curl_attempts() {
    local expected="$1"
    local actual
    actual="$(<"$attempts_file")"
    if [[ "$actual" != "$expected" ]]; then
        fail "expected ${expected} curl attempt(s), got ${actual}"
    fi
}

curl() {
    local request_url="${!#}"
    local fail_with_body_enabled=false
    local saw_fail_with_body=false
    local connect_timeout='' max_time=''
    local attempt
    attempt="$(record_curl_attempt)"

    while (($# > 0)); do
        case "$1" in
            --fail-with-body)
                fail_with_body_enabled=true
                saw_fail_with_body=true
                ;;
            --no-fail)
                ;;
            --no-fail-with-body)
                fail_with_body_enabled=false
                ;;
            --connect-timeout)
                shift
                connect_timeout="$1"
                ;;
            --max-time)
                shift
                max_time="$1"
                ;;
        esac
        shift
    done

    [[ "$saw_fail_with_body" == true ]] || {
        echo "curl did not receive --fail-with-body" >&2
        return 90
    }
    [[ "$request_url" == "$MOCK_CURL_EXPECTED_URL" ]] || {
        echo "curl received an unexpected request URL" >&2
        return 92
    }
    [[ "$connect_timeout" == "${MOCK_CURL_EXPECTED_CONNECT_TIMEOUT:-10}" &&
        "$max_time" == "${MOCK_CURL_EXPECTED_MAX_TIME:-30}" ]] || {
        echo "curl received unexpected timeout budgets: ${connect_timeout}/${max_time}" >&2
        return 98
    }

    case "$MOCK_CURL_MODE" in
        failure)
            [[ "$fail_with_body_enabled" == true ]] || {
                echo "curl failure mode did not retain --fail-with-body" >&2
                return 93
            }
            printf '{"error":"rate limited"}\n'
            echo "curl: (22) The requested URL returned error: 429" >&2
            return 22
            ;;
        no-response | no-response-then-success)
            if [[ "$MOCK_CURL_MODE" == "no-response-then-success" ]] &&
                ((attempt > 1)); then
                printf '%s\n' "$MOCK_CURL_RETRY_SUCCESS_BODY"
                return 0
            fi
            echo "curl: (28) Operation timed out with 0 bytes received" >&2
            return 28
            ;;
        *)
            echo "unexpected mock curl mode: $MOCK_CURL_MODE" >&2
            return 97
            ;;
    esac
}

run_request() {
    if runner_api_curl "$@" >"$stdout_file" 2>"$stderr_file"; then
        request_status=0
    else
        request_status=$?
    fi
}

run_wait_for_run() {
    if runner_wait_for_run "$1" 2 >"$stdout_file" 2>"$stderr_file"; then
        request_status=0
    else
        request_status=$?
    fi
}

export E2E_API_URL="https://okou-api-preview-pr-27981.vm0.workers.dev/"
export E2E_API_TOKEN="sensitive-api-token"
export VERCEL_AUTOMATION_BYPASS_SECRET="sensitive-bypass-secret"
payload='{"secret":"sensitive-request-payload"}'

MOCK_CURL_MODE=failure
MOCK_CURL_EXPECTED_URL="https://okou-api-preview-pr-27981.vm0.workers.dev/api/chat/events?cursor=sensitive-query-value"
run_request "/api/chat/events?cursor=sensitive-query-value" -X POST -d "$payload"
assert_status 22
assert_file_equals $'{"error":"rate limited"}\n' "$stdout_file"
assert_file_equals \
    $'curl: (22) The requested URL returned error: 429\nrunner_api_curl failed: url=https://okou-api-preview-pr-27981.vm0.workers.dev/api/chat/events curl_status=22\n' \
    "$stderr_file"
assert_file_excludes "$stderr_file" "$E2E_API_TOKEN"
assert_file_excludes "$stderr_file" "$VERCEL_AUTOMATION_BYPASS_SECRET"
assert_file_excludes "$stderr_file" "sensitive-request-payload"
assert_file_excludes "$stderr_file" "sensitive-query-value"

# A stalled request produces no response at all, so a plain GET is sent again.
# See the merge-group Turbo run 33464652878, where four runner shards gave up
# on GET /api/runs/:id/context after 30s while the API answered 200 in 30-44s.
MOCK_CURL_EXPECTED_CONNECT_TIMEOUT=5
MOCK_CURL_EXPECTED_MAX_TIME=5
MOCK_CURL_EXPECTED_URL="https://okou-api-preview-pr-27981.vm0.workers.dev/api/runs/run-1/context"
stall_stderr=$'curl: (28) Operation timed out with 0 bytes received\n'
retry_stderr=$'runner_api_curl retrying https://okou-api-preview-pr-27981.vm0.workers.dev/api/runs/run-1/context after timeout (attempt 1 of 2)\n'

# Polling helpers merge transport streams before parsing. A recovered timeout
# must therefore be quiet so the successful response remains one JSON value.
MOCK_CURL_EXPECTED_URL="https://okou-api-preview-pr-27981.vm0.workers.dev/api/chat-threads/thread-1/event-rows?sinceSeqId=0&limit=50"
MOCK_CURL_MODE=no-response-then-success
MOCK_CURL_RETRY_SUCCESS_BODY='{"rows":[{"id":"ev-1","seqId":1,"eventType":"run.completed","runId":"run-1"}]}'
reset_curl_attempts
AXIOM_TOKEN_TELEMETRY="" THREAD_ID="thread-1" RUNNER_RUN_POLL_INTERVAL_SECONDS=0 run_wait_for_run "run-1"
assert_status 0
assert_curl_attempts 2
assert_file_equals $'{"id":"run-1","status":"completed"}\n' "$stdout_file"
assert_file_equals '' "$stderr_file"
jq -e '.id == "run-1" and .status == "completed"' "$stdout_file" \
    >/dev/null || fail "poll response was not one completed-run JSON document"

MOCK_CURL_MODE=no-response
MOCK_CURL_EXPECTED_URL="https://okou-api-preview-pr-27981.vm0.workers.dev/api/runs/run-1/context"
reset_curl_attempts
run_request "/api/runs/run-1/context"
assert_status 28
assert_curl_attempts 2
assert_file_equals '' "$stdout_file"
assert_file_equals \
    "${stall_stderr}${retry_stderr}${stall_stderr}"$'runner_api_curl failed: url=https://okou-api-preview-pr-27981.vm0.workers.dev/api/runs/run-1/context curl_status=28\nrunner_api_curl timed out waiting for a complete response from https://okou-api-preview-pr-27981.vm0.workers.dev/api/runs/run-1/context with a 5s per-attempt deadline across 2 attempt(s). The API may still complete the request.\n' \
    "$stderr_file"
assert_file_excludes "$stderr_file" "$E2E_API_TOKEN"
assert_file_excludes "$stderr_file" "$VERCEL_AUTOMATION_BYPASS_SECRET"

# A write may already have been applied by the API, so it is never repeated.
MOCK_CURL_EXPECTED_CONNECT_TIMEOUT=10
MOCK_CURL_EXPECTED_MAX_TIME=30
MOCK_CURL_EXPECTED_URL="https://okou-api-preview-pr-27981.vm0.workers.dev/api/chat/events"

MOCK_CURL_MODE=no-response
reset_curl_attempts
run_request "/api/chat/events" -X POST -d "$payload"
assert_status 28
assert_curl_attempts 1
assert_file_excludes "$stderr_file" "sensitive-request-payload"

MOCK_CURL_MODE=no-response
reset_curl_attempts
run_request "/api/chat/events" -d "$payload"
assert_status 28
assert_curl_attempts 1

# Existing caller overrides still apply to each eligible attempt.
MOCK_CURL_MODE=no-response-then-success
MOCK_CURL_EXPECTED_CONNECT_TIMEOUT=2
MOCK_CURL_EXPECTED_MAX_TIME=3
reset_curl_attempts
E2E_CURL_CONNECT_TIMEOUT_SECONDS=2 E2E_CURL_MAX_TIME_SECONDS=3 run_request "/api/chat/events"
assert_status 0
assert_curl_attempts 2

echo "runner_api_curl tests passed"

# Exercise the real timeout/recovery boundary, not just the mocked curl options.
# This isolated HTTP fixture never answers the first attempt and answers the
# second immediately. An old 30-second attempt cannot finish inside this test.
node --input-type=module - "$runner_chat_helper" <<'JS'
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createServer } from 'node:http';
import { test } from 'node:test';
import { promisify } from 'node:util';

test('a stalled request retries within the five-second attempt budget', { timeout: 15000 }, async (t) => {
    let requests = 0;
    const server = createServer((_request, response) => {
        requests += 1;
        if (requests > 1) {
            response.end('{"recovered":true}');
        }
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    try {
        const address = server.address();
        assert.ok(address && typeof address !== 'string');
        const { stdout, stderr } = await promisify(execFile)('bash', [
            '-c', 'source "$1"; runner_api_curl /api/probe',
            'runner-api-timeout', process.argv[2],
        ], {
            signal: t.signal,
            env: {
                ...process.env,
                E2E_API_URL: `http://127.0.0.1:${address.port}`,
                E2E_CURL_CONNECT_TIMEOUT_SECONDS: '',
                E2E_CURL_MAX_TIME_SECONDS: '',
            },
        });
        assert.deepEqual(JSON.parse(stdout), { recovered: true });
        assert.equal(stderr, '');
        assert.equal(requests, 2);
    } finally {
        server.closeAllConnections();
        await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()));
    }
});
JS
