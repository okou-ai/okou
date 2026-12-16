#!/usr/bin/env bats

# Independent chat threads on one member must have separate runtime sessions.

load '../../helpers/setup'
load '../../helpers/runner-chat'
load '../../helpers/runner-api'

setup() {
    runner_e2e_use_mock_codex_profile
    runner_e2e_require_environment
    runner_e2e_setup_test
    FIRST_RUN_ID=""
    FIRST_THREAD_ID=""
    SECOND_RUN_ID=""
    SECOND_THREAD_ID=""
}

teardown() {
    if [[ -n "${FIRST_RUN_ID:-}" ]]; then
        runner_e2e_cancel_run "$FIRST_RUN_ID" >/dev/null 2>&1 || true
    fi
    if [[ -n "${SECOND_RUN_ID:-}" ]]; then
        runner_e2e_cancel_run "$SECOND_RUN_ID" >/dev/null 2>&1 || true
    fi
    if [[ -n "${FIRST_THREAD_ID:-}" ]]; then
        runner_e2e_delete_chat_thread "$FIRST_THREAD_ID" >/dev/null 2>&1 || true
    fi
    if [[ -n "${SECOND_THREAD_ID:-}" ]]; then
        runner_e2e_delete_chat_thread "$SECOND_THREAD_ID" >/dev/null 2>&1 || true
    fi
}

@test "independent chat threads use separate runtime sessions" {
    run runner_e2e_start_mock_shell_chat_run \
        "$(runner_e2e_codex_session_probe "FIRST_$TEST_ID")"
    echo "$output"
    assert_success
    FIRST_RUN_ID=$(jq -er '.runId | select(type == "string" and length > 0)' <<<"$output")
    FIRST_THREAD_ID=$(jq -er '.threadId | select(type == "string" and length > 0)' <<<"$output")

    run runner_wait_for_run "$FIRST_RUN_ID" 180
    echo "$output"
    assert_success
    local first_session_id
    first_session_id=$(runner_e2e_codex_session_from_output "$FIRST_THREAD_ID" "$FIRST_RUN_ID" "FIRST_$TEST_ID")

    run runner_e2e_start_mock_shell_chat_run \
        "$(runner_e2e_codex_session_probe "SECOND_$TEST_ID")"
    echo "$output"
    assert_success
    SECOND_RUN_ID=$(jq -er '.runId | select(type == "string" and length > 0)' <<<"$output")
    SECOND_THREAD_ID=$(jq -er '.threadId | select(type == "string" and length > 0)' <<<"$output")

    run runner_wait_for_run "$SECOND_RUN_ID" 180
    echo "$output"
    assert_success
    local second_session_id
    second_session_id=$(runner_e2e_codex_session_from_output "$SECOND_THREAD_ID" "$SECOND_RUN_ID" "SECOND_$TEST_ID")

    [[ "$SECOND_THREAD_ID" != "$FIRST_THREAD_ID" ]]
    [[ "$second_session_id" != "$first_session_id" ]]
}
