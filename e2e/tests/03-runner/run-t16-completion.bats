#!/usr/bin/env bats

# Run completion coverage through the chat and run APIs.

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

@test "completed chat run exposes native history and published outputs" {
    local marker="RUN_COMPLETED_${TEST_ID}"
    run runner_e2e_start_mock_shell_chat_run "$(runner_e2e_codex_session_probe "$marker")"
    echo "$output"
    assert_success
    RUN_ID=$(jq -er '.runId | select(type == "string" and length > 0)' <<<"$output")
    THREAD_ID=$(jq -er '.threadId | select(type == "string" and length > 0)' <<<"$output")

    run runner_e2e_wait_for_run_status "$RUN_ID" completed 180
    echo "$output"
    assert_success

    run runner_e2e_codex_session_from_output "$THREAD_ID" "$RUN_ID" "$marker"
    assert_success
}
