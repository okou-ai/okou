#!/usr/bin/env bats

# Auto/OpenRouter completion and billable platform usage through public APIs.

load '../../helpers/setup'
load '../../helpers/runner-chat'
load '../../helpers/runner-api'

BATS_TEST_RETRIES=1

setup() {
    local credentials="/tmp/e2e-api-credentials-runner-real-codex-built-in.json"
    export E2E_API_TOKEN E2E_API_URL
    E2E_API_TOKEN="$(jq -er '.token | select(type == "string" and length > 0)' "$credentials")"
    E2E_API_URL="$(jq -er '.apiUrl | select(type == "string" and length > 0)' "$credentials")"
    runner_e2e_require_environment
    runner_e2e_setup_live_test
}

teardown() {
    runner_e2e_teardown_test
}

@test "auto reports billable model usage without network details" {
    # This account has no personal subscription: Auto is the only platform model.
    run runner_api_curl "/api/run-models"
    echo "$output"
    assert_success
    run jq -e '
        (.models | length == 1) and
        .models[0].model == "auto" and
        .models[0].memberEffective.providerType == "built-in" and
        .models[0].memberEffective.credentialScope == "org" and
        .models[0].modelProviderId == null
    ' <<<"$output"
    echo "$output"
    assert_success

    # OpenRouter response cache hits have zero billable usage. Vary the
    # prompt on every attempt, including Bats retries.
    local prompt
    prompt="Briefly confirm that the Auto runner is responding. Request ID $(_runner_uuid)"
    run runner_chat_send "$prompt" "" "auto"
    echo "$output"
    assert_success
    RUN_ID=$(jq -er '.runId | select(type == "string" and length > 0)' <<<"$output")
    THREAD_ID=$(jq -er '.threadId | select(type == "string" and length > 0)' <<<"$output")

    run runner_wait_for_run "$RUN_ID" 180
    echo "$output"
    assert_success
    run jq -e '
        .status == "completed"
    ' <<<"$output"
    echo "$output"
    assert_success

    run _wait_for_runner_chat_completion "$THREAD_ID" "$RUN_ID" 60
    echo "$output"
    assert_success

    # The billing account has no Debug Run window. Delivery is deferred,
    # so check at completion and again after public usage reconciliation.
    run runner_e2e_assert_no_network_logs "$RUN_ID"
    assert_success

    # Preview deployments do not schedule the production usage cron. Keep a
    # successor active until cancellation triggers public usage reconciliation
    # for this organization; an ordinary answer can finish before we cancel it.
    local billable_run_id="$RUN_ID"
    local settlement_prompt
    settlement_prompt=$(cat <<'EOF'
Run this command with Bash in the foreground: python3 -c 'import signal; signal.pause()'
Wait for it to exit before replying. Do not background it; this run will be cancelled externally.
EOF
)
    run runner_chat_send \
        "$settlement_prompt" \
        "$THREAD_ID" \
        ""
    echo "$output"
    assert_success
    # Teardown must own the successor if waiting or cancellation fails.
    RUN_ID=$(jq -er \
        '.runId | select(type == "string" and length > 0)' \
        <<<"$output")

    run runner_e2e_wait_for_run_status "$RUN_ID" running
    echo "$output"
    assert_success

    run runner_e2e_cancel_run "$RUN_ID"
    echo "$output"
    assert_success
    run jq -e '.status == "cancelled"' <<<"$output"
    echo "$output"
    assert_success
    run runner_e2e_wait_for_chat_event \
        "$THREAD_ID" \
        "$RUN_ID" \
        run.cancelled
    echo "$output"
    assert_success

    # This fixture uses the default Auto runtime; selection and billing identity
    # are distinct. Both public projections must retain its runtime preset.
    local runtime_model="@preset/okou-1-0"
    run runner_e2e_wait_for_usage_event \
        "$THREAD_ID" \
        "$billable_run_id" \
        "$runtime_model"
    echo "$output"
    assert_success

    run runner_e2e_wait_for_usage_record "$THREAD_ID" "$runtime_model"
    echo "$output"
    assert_success
    local usage_record="$output"
    run jq -e --arg threadId "$THREAD_ID" --arg provider "$runtime_model" '
        any(.rows[]?;
            .threadId == $threadId and
            .credits > 0 and
            .tokens > 0 and
            any(.breakdown[]?;
                .kind == "model" and
                any(.providers[]?;
                    .provider == $provider and .credits > 0
                )
            )
        )
    ' <<<"$usage_record"
    echo "$output"
    assert_success

    # Settled usage proves the first Run made a billable model request.
    run runner_e2e_assert_no_network_logs "$billable_run_id"
    assert_success
}
