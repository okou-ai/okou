#!/usr/bin/env bats

# Mock Codex resume test through two supported sends on the same chat thread.

load '../../helpers/setup'
load '../../helpers/runner-chat'
load '../../helpers/runner-api'

setup() {
    runner_e2e_use_mock_codex_profile
    runner_e2e_require_environment
    runner_e2e_setup_test
}

teardown() {
    runner_e2e_teardown_test
}

@test "second chat turn resumes the mock codex session" {
    run runner_e2e_start_mock_shell_chat_run "$(runner_e2e_codex_session_probe "FIRST_$TEST_ID")"
    assert_success
    RUN_ID=$(jq -er '.runId' <<<"$output")
    THREAD_ID=$(jq -er '.threadId' <<<"$output")
    local first_run="$RUN_ID" first_session
    run runner_wait_for_run "$RUN_ID" 180
    assert_success
    first_session=$(runner_e2e_codex_session_from_output "$THREAD_ID" "$RUN_ID" "FIRST_$TEST_ID")

    run runner_e2e_continue_chat_run "$THREAD_ID" "$(runner_e2e_codex_session_probe "SECOND_$TEST_ID")"
    assert_success
    assert_equal "$(jq -er '.threadId' <<<"$output")" "$THREAD_ID"
    RUN_ID=$(jq -er '.runId' <<<"$output")
    [[ "$RUN_ID" != "$first_run" ]]
    run runner_wait_for_run "$RUN_ID" 180
    assert_success
    run runner_e2e_codex_session_from_output "$THREAD_ID" "$RUN_ID" "SECOND_$TEST_ID"
    assert_success
    assert_output "$first_session"
}
