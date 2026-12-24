#!/usr/bin/env bash

runner_e2e_require_environment() {
    require_runner_api_credentials || return
    command -v curl >/dev/null || return
    command -v jq >/dev/null
}

# Behavioral probes need deterministic shell output from the mock Codex
# runtime, not a real model completion. The existing mock-Claude organization
# also exposes this native Codex route; its Claude route and the separate
# real-model accounts remain untouched.
runner_e2e_use_mock_codex_profile() {
    local credentials="/tmp/e2e-api-credentials-runner-mock-claude.json"
    local token api_url
    # An unsuccessful selection must not leave a stale mock marker behind.
    unset E2E_RUNNER_PROFILE E2E_MOCK_CODEX_MODEL
    token="$(jq -er '.token | select(type == "string" and length > 0)' "$credentials")" || return 1
    api_url="$(jq -er '.apiUrl | select(type == "string" and length > 0)' "$credentials")" || return 1
    export E2E_API_TOKEN="$token" E2E_API_URL="$api_url"
    export E2E_RUNNER_PROFILE="mock-codex" E2E_MOCK_CODEX_MODEL="gpt-6-astra"
}

runner_e2e_setup_test() {
    TEST_ID="${E2E_RUNNER_SHARD_INDEX:-local}-$(date +%s)-$RANDOM"
    THREAD_ID=""
    RUN_ID=""
    CONNECTOR_ACCOUNT_ID=""
}

runner_e2e_setup_live_test() {
    runner_e2e_setup_test
    RUNNER_CHAT_THREAD_RECORD="$BATS_TEST_TMPDIR/thread-id"
}

runner_e2e_teardown_test() {
    local connector_slug="${1:-}"
    if [[ -n "${RUNNER_CHAT_THREAD_RECORD:-}" && -s "$RUNNER_CHAT_THREAD_RECORD" ]]; then
        THREAD_ID=$(<"$RUNNER_CHAT_THREAD_RECORD")
    fi
    if [[ -n "${RUN_ID:-}" ]]; then
        runner_e2e_cancel_run "$RUN_ID" >/dev/null 2>&1 || true
    fi
    if [[ -n "${THREAD_ID:-}" ]]; then
        runner_e2e_delete_chat_thread "$THREAD_ID" >/dev/null 2>&1 || true
    fi
    if [[ -n "$connector_slug" && -n "${CONNECTOR_ACCOUNT_ID:-}" ]]; then
        runner_e2e_delete_connector_account \
            "$connector_slug" \
            "$CONNECTOR_ACCOUNT_ID" \
            >/dev/null 2>&1 || true
    fi
}

runner_e2e_connect_manual_connector() {
    local connector_slug="$1"
    local auth_method="$2"
    local values="$3"
    local existing_connection_id="${4:-}"
    local account payload response returned_connection_id
    if [[ -n "$existing_connection_id" ]]; then
        account=$(jq -nc \
            --arg connectionId "$existing_connection_id" \
            '{intent: "reconnect", connectionId: $connectionId}')
    else
        account='{"intent":"add"}'
    fi
    payload=$(jq -nc \
        --arg authMethod "$auth_method" \
        --argjson account "$account" \
        --argjson values "$values" \
        '{authMethod: $authMethod, account: $account, values: $values}')
    local grant_status=0
    response=$(runner_api_curl "/api/connectors/${connector_slug}/manual-grant" \
        -X POST \
        -d "$payload") || grant_status=$?
    if ((grant_status != 0)); then
        # The response was buffered above. Report only fixed API error codes
        # and public form descriptors, never submitted values or raw bodies.
        local diagnostic
        diagnostic=$(jq -er '
            .error as $error |
            ["BAD_REQUEST", "UNAUTHORIZED", "FORBIDDEN", "NOT_FOUND", "CONFLICT",
             "PROVIDER_UNAVAILABLE", "INTERNAL_SERVER_ERROR"] as $codes |
            (if ($codes | index($error.code)) != null then $error.code else "REQUEST_FAILED" end) as $code |
            ($error.message // "") as $message |
            if ($message | type) == "string" and
               ($message | test("^(Unknown manual grant field\\(s\\)\\. Expected: |Missing required manual grant field\\(s\\): )[A-Za-z][A-Za-z0-9_, -]{0,511}$"))
            then $code + ": " + $message
            else $code
            end
        ' <<<"$response" 2>/dev/null) || diagnostic="REQUEST_FAILED"
        printf 'Manual connector grant failed: %s\n' "$diagnostic" >&2
        return "$grant_status"
    fi
    returned_connection_id=$(jq -er \
        '.connectionId | select(type == "string" and length > 0)' \
        <<<"$response") || return

    if [[ -n "$existing_connection_id" ]]; then
        [[ "$returned_connection_id" == "$existing_connection_id" ]] || return
    else
        local default_payload default_response
        default_payload=$(jq -nc \
            --arg connectorSlug "$connector_slug" \
            '{target: {kind: "builtin", connectorSlug: $connectorSlug}}')
        default_response=$(runner_api_curl \
            "/api/connector-accounts/${returned_connection_id}/default" \
            -X POST \
            -d "$default_payload") || return
        jq -e \
            --arg connectionId "$returned_connection_id" \
            '.id == $connectionId and .isDefault == true' \
            <<<"$default_response" \
            >/dev/null || return
    fi

    printf '%s\n' "$response"
}

runner_e2e_connect_no_auth_connector() {
    local connector_slug="$1"
    local auth_method="$2"
    local existing_connection_id="${3:-}"
    local account payload response returned_connection_id
    if [[ -n "$existing_connection_id" ]]; then
        account=$(jq -nc \
            --arg connectionId "$existing_connection_id" \
            '{intent: "reconnect", connectionId: $connectionId}')
    else
        account='{"intent":"add"}'
    fi
    payload=$(jq -nc \
        --arg authMethod "$auth_method" \
        --argjson account "$account" \
        '{authMethod: $authMethod, account: $account}')
    local grant_status=0
    response=$(runner_api_curl "/api/connectors/${connector_slug}/no-auth" \
        -X POST \
        -d "$payload") || grant_status=$?
    if ((grant_status != 0)); then
        # Report only fixed API error codes, never raw response bodies.
        local diagnostic
        diagnostic=$(jq -er '
            .error as $error |
            ["BAD_REQUEST", "UNAUTHORIZED", "FORBIDDEN", "NOT_FOUND", "CONFLICT",
             "PROVIDER_UNAVAILABLE", "INTERNAL_SERVER_ERROR"] as $codes |
            if ($codes | index($error.code)) != null then $error.code else "REQUEST_FAILED" end
        ' <<<"$response" 2>/dev/null) || diagnostic="REQUEST_FAILED"
        printf 'No-auth connector grant failed: %s\n' "$diagnostic" >&2
        return "$grant_status"
    fi
    returned_connection_id=$(jq -er \
        '.connectionId | select(type == "string" and length > 0)' \
        <<<"$response") || return

    if [[ -n "$existing_connection_id" ]]; then
        [[ "$returned_connection_id" == "$existing_connection_id" ]] || return
    else
        local default_payload default_response
        default_payload=$(jq -nc \
            --arg connectorSlug "$connector_slug" \
            '{target: {kind: "builtin", connectorSlug: $connectorSlug}}')
        default_response=$(runner_api_curl \
            "/api/connector-accounts/${returned_connection_id}/default" \
            -X POST \
            -d "$default_payload") || return
        jq -e \
            --arg connectionId "$returned_connection_id" \
            '.id == $connectionId and .isDefault == true' \
            <<<"$default_response" \
            >/dev/null || return
    fi

    printf '%s\n' "$response"
}

runner_e2e_delete_connector_account() {
    local connector_slug="$1"
    local connection_id="$2"
    local payload
    payload=$(jq -nc \
        --arg connectorSlug "$connector_slug" \
        '{target: {kind: "builtin", connectorSlug: $connectorSlug}}')
    runner_api_curl "/api/connector-accounts/${connection_id}" \
        -X DELETE \
        -d "$payload"
}

runner_e2e_upload_text() {
    local filename="$1"
    local content="$2"
    local content_type="text/plain"
    local size payload prepared upload_id upload_url completed header
    local upload_body upload_status=0
    local -a upload_headers=()
    local -a upload_header_args=()

    size=$(printf '%s' "$content" | wc -c | tr -d '[:space:]')
    payload=$(jq -nc \
        --arg filename "$filename" \
        --arg contentType "$content_type" \
        --argjson size "$size" \
        '{filename: $filename, contentType: $contentType, size: $size}')
    prepared=$(runner_api_curl "/api/uploads/prepare" \
        -X POST \
        -d "$payload") || return
    upload_url=$(jq -er '.uploadUrl | select(type == "string" and length > 0)' \
        <<<"$prepared") || return
    upload_id=$(jq -er '.id | select(type == "string" and length > 0)' \
        <<<"$prepared") || return
    mapfile -t upload_headers < <(jq -r \
        '.uploadHeaders | to_entries[] | "\(.key): \(.value)"' \
        <<<"$prepared")
    for header in "${upload_headers[@]}"; do
        upload_header_args+=(-H "$header")
    done

    upload_body=$(mktemp "${BATS_TEST_TMPDIR:-/tmp}/runner-e2e-upload.XXXXXX") || return
    printf '%s' "$content" >"$upload_body" || {
        rm -f "$upload_body"
        return 1
    }
    curl -fsS \
        --connect-timeout "${E2E_CURL_CONNECT_TIMEOUT_SECONDS:-10}" \
        --max-time "${E2E_CURL_MAX_TIME_SECONDS:-30}" \
        -X PUT \
        "${upload_header_args[@]}" \
        --data-binary "@${upload_body}" \
        "$upload_url" \
        >/dev/null || upload_status=$?
    rm -f "$upload_body"
    ((upload_status == 0)) || return "$upload_status"

    payload=$(jq -nc \
        --arg id "$upload_id" \
        --arg contentType "$content_type" \
        '{id: $id, contentType: $contentType}')
    completed=$(runner_api_curl "/api/uploads/complete" \
        -X POST \
        -d "$payload") || return
    jq -ce '{id, filename, contentType, size}' <<<"$completed"
}

runner_e2e_cancel_run() {
    local run_id="$1"
    runner_api_curl "/api/runs/${run_id}/cancel" -X POST
}

runner_e2e_wait_for_run_status() {
    local run_id="$1"
    local expected_status="$2"
    local timeout_seconds="${3:-90}"
    local started_at=$SECONDS
    local thread_id="" queue='{}' events='{}' run_status=""
    thread_id="$(_runner_thread_id_for_run "$run_id" || true)"

    while ((SECONDS - started_at < timeout_seconds)); do
        if [[ "$expected_status" == "running" ]]; then
            if queue=$(runner_api_curl "/api/runs/queue" 2>&1) &&
                jq -e --arg runId "$run_id" 'any(.runningTasks[]?; .runId == $runId)' <<<"$queue" >/dev/null; then
                jq -cn --arg runId "$run_id" '{id: $runId, status: "running"}'
                return 0
            fi
        fi

        if [[ -n "$thread_id" ]] && events=$(runner_chat_event_rows "$thread_id" 2>&1); then
            run_status="$(_runner_terminal_status_from_events "$events" "$run_id")"
            if [[ "$run_status" == "$expected_status" ]]; then
                jq -cn --arg runId "$run_id" --arg status "$run_status" '{id: $runId, status: $status}'
                return 0
            fi
            case "$run_status" in
                completed|failed|timeout|cancelled)
                    echo "Run ${run_id} reached terminal status ${run_status@Q}; expected ${expected_status@Q}" >&2
                    echo "Last chat events: ${events}" >&2
                    return 1
                    ;;
            esac
        fi
        sleep 2
    done

    echo "Timed out waiting for run ${run_id} to reach ${expected_status@Q}" >&2
    echo "Last queue response: ${queue}" >&2
    echo "Last chat events: ${events}" >&2
    return 1
}

runner_e2e_shell_prompt() {
    local script="$1"
    printf '@shell@\nexport npm_config_audit=false\n%s\n@end-shell@' "$script"
}

runner_e2e_start_mock_shell_chat_run() {
    local prompt="$1"
    local shell_prompt
    runner_e2e_require_mock_codex_profile || return 1
    shell_prompt=$(runner_e2e_shell_prompt "$prompt")
    runner_chat_send \
        "$shell_prompt" \
        "" \
        "$E2E_MOCK_CODEX_MODEL"
}

runner_e2e_continue_chat_run() {
    local thread_id="$1"
    local prompt="$2"
    local shell_prompt
    shell_prompt=$(runner_e2e_shell_prompt "$prompt")
    runner_chat_send "$shell_prompt" "$thread_id" ""
}

runner_e2e_start_mock_checkpointed_chat_run() {
    local checkpoint_script="$1"
    local continuation_script="$2"
    local shell_prompt
    runner_e2e_require_mock_codex_profile || return 1
    shell_prompt=$(printf '@shell-checkpoint@\n%s\n@continue@\n%s' \
        "$checkpoint_script" \
        "$continuation_script")
    runner_chat_send "$shell_prompt" "" "$E2E_MOCK_CODEX_MODEL"
}

runner_e2e_delete_chat_thread() {
    local thread_id="$1"
    runner_api_curl "/api/chat-threads/${thread_id}" -X DELETE
}

runner_e2e_delete_workflow() {
    local workflow_id="$1"
    runner_api_curl "/api/workflows/${workflow_id}" -X DELETE
}

runner_e2e_wait_for_chat_event() {
    local thread_id="$1"
    local run_id="$2"
    local event_type="$3"
    local timeout_seconds="${4:-90}"
    local started_at=$SECONDS
    local last_events='{}'

    while ((SECONDS - started_at < timeout_seconds)); do
        if last_events=$(runner_chat_event_rows "$thread_id" 2>&1) &&
            jq -e \
                --arg runId "$run_id" \
                --arg eventType "$event_type" \
                'any(.rows[]?; .runId == $runId and .eventType == $eventType)' \
                <<<"$last_events" >/dev/null; then
            printf '%s\n' "$last_events"
            return 0
        fi
        sleep 2
    done

    echo "Timed out waiting for ${event_type@Q} for run ${run_id}" >&2
    echo "Last chat events: ${last_events}" >&2
    return 1
}

runner_e2e_thread_usage() {
    local thread_id="$1"
    local run_id="$2"
    local payload
    payload=$(jq -nc --arg runId "$run_id" '{chatEventIds: [$runId]}')
    runner_api_curl "/api/chat-threads/${thread_id}/usage" -X POST -d "$payload"
}

runner_e2e_wait_for_usage_event() {
    local thread_id="$1"
    local run_id="$2"
    local provider="$3"
    local timeout_seconds="${4:-90}"
    local started_at=$SECONDS
    local last_usage='{}'

    while ((SECONDS - started_at < timeout_seconds)); do
        if last_usage=$(runner_e2e_thread_usage "$thread_id" "$run_id" 2>&1) &&
            jq -e \
                --arg runId "$run_id" \
                --arg provider "$provider" '
                    any(.runs[]?;
                        .runId == $runId and
                        (.usage.totalCredits > 0) and
                        any(.usage.breakdown[]?;
                            .kind == "model" and
                            any(.providers[]?;
                                .provider == $provider and .credits > 0
                            )
                        )
                    )
                ' <<<"$last_usage" >/dev/null; then
            printf '%s\n' "$last_usage"
            return 0
        fi
        sleep 2
    done

    echo "Timed out waiting for usage from ${provider@Q} for run ${run_id}" >&2
    echo "Last thread usage: ${last_usage}" >&2
    return 1
}

runner_e2e_usage_record() {
    runner_api_curl "/api/usage/record?page=1&pageSize=100&scope=mine&range=24h&tz=UTC&source=chat"
}

runner_e2e_wait_for_usage_record() {
    local thread_id="$1"
    local provider="$2"
    local timeout_seconds="${3:-90}"
    local started_at=$SECONDS
    local last_record='{}'

    while ((SECONDS - started_at < timeout_seconds)); do
        if last_record=$(runner_e2e_usage_record 2>&1) &&
            jq -e \
                --arg threadId "$thread_id" \
                --arg provider "$provider" '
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
                ' <<<"$last_record" >/dev/null; then
            printf '%s\n' "$last_record"
            return 0
        fi
        sleep 2
    done

    echo "Timed out waiting for the usage record for thread ${thread_id}" >&2
    echo "Last usage record: ${last_record}" >&2
    return 1
}

runner_e2e_assert_no_usage_for_thread() {
    local thread_id="$1"
    local run_id="$2"
    local observation_seconds="${3:-10}"
    local started_at=$SECONDS
    local usage record

    while :; do
        usage=$(runner_e2e_thread_usage "$thread_id" "$run_id") || return
        record=$(runner_e2e_usage_record) || return
        if ! jq -e --arg runId "$run_id" '
            all(.runs[]?; .runId != $runId)
        ' <<<"$usage" >/dev/null; then
            echo "Run ${run_id} unexpectedly returned thread usage: ${usage}" >&2
            return 1
        fi
        if ! jq -e --arg threadId "$thread_id" '
            all(.rows[]?; .threadId != $threadId)
        ' <<<"$record" >/dev/null; then
            echo "Thread ${thread_id} unexpectedly appeared in usage records: ${record}" >&2
            return 1
        fi
        if ((SECONDS - started_at >= observation_seconds)); then
            break
        fi
        sleep 2
    done

    jq -cn --arg runId "$run_id" --arg threadId "$thread_id" \
        '{runId: $runId, threadId: $threadId, usageCredits: 0}'
}

runner_e2e_network_logs() {
    local run_id="$1"
    local dataset start_time apl
    dataset="$(_runner_axiom_dataset_name "sandbox-telemetry-network")"
    start_time="$(date -u -d '1 hour ago' '+%Y-%m-%dT%H:%M:%SZ')"
    apl="['${dataset}'] | where _time >= datetime(\"${start_time}\") | where runId == \"${run_id}\" | order by _time asc | limit 500"
    _runner_axiom_query "$apl" "${2:-}"
}

runner_e2e_assert_ordinary_run_traffic() {
    local run_id="$1" dataset apl operations logs remaining
    local deadline=$((SECONDS + ${2:-30}))
    dataset="$(_runner_axiom_dataset_name "sandbox-op-log")"
    apl="['${dataset}'] | where run_id == \"${run_id}\" | where op_type in (\"sandbox_network_summary\", \"model_provider_request\") | project op_type, conn_count | limit 2"
    # An empty network dataset alone cannot distinguish an ordinary Run from
    # missing telemetry. Require a positive traffic summary and never print rows.
    while (( (remaining = deadline - SECONDS) > 0 )); do
        if operations="$(_runner_axiom_query "$apl" "$remaining" 2>/dev/null)" &&
            jq -e 'length > 0' <<<"$operations" >/dev/null; then
            if ! jq -e 'length == 1 and .[0].op_type == "sandbox_network_summary" and
                (.[0].conn_count | type == "number" and . > 0)' <<<"$operations" >/dev/null; then
                echo "Expected only a traffic summary for ordinary run $run_id" >&2
                return 1
            fi
            remaining=$((deadline - SECONDS))
            if (( remaining <= 0 )) || ! logs="$(runner_e2e_network_logs "$run_id" "$remaining" 2>/dev/null)"; then
                echo "Cannot verify network telemetry for ordinary run $run_id" >&2
                return 1
            fi
            if ! jq -e 'length == 0' <<<"$logs" >/dev/null; then
                echo "Unexpected network details for ordinary run $run_id" >&2
                return 1
            fi
            return 0
        fi
        sleep 2
    done
    echo "Missing traffic summary for ordinary run $run_id" >&2
    return 1
}

runner_e2e_assert_network_content_omitted() {
    # Axiom returns nulls for absent columns, including individual header names.
    jq -e --arg marker "$1" '
        if tostring | contains($marker) then error("Private marker in network telemetry") end |
        all(.[] | to_entries[] | select(.value != null);
            if .key == "request_headers" or .key == "response_headers" then
                ((.value | type) == "object" and all(.value[]; . == null)) or
                    error("Populated \(.key) (\(.value | type))")
            elif .key | test("^(request|response)_(headers|body)($|[._])") then
                error("Populated HTTP content field (\(.value | type))")
            else true end)
    ' >/dev/null
}

runner_e2e_wait_for_chat_text() {
    local thread_id="$1"
    local run_id="$2"
    local expected="$3"
    local timeout_seconds="${4:-90}"
    local started_at=$SECONDS
    local last_events='{}'
    local matched_text=""

    while ((SECONDS - started_at < timeout_seconds)); do
        if last_events=$(runner_chat_event_rows "$thread_id" 2>&1) &&
            matched_text=$(jq -er --arg runId "$run_id" --arg expected "$expected" '
                [
                    .rows[]?
                    | select(.eventType == "output.message" and .runId == $runId)
                    | .payload.content
                    | select(type == "string" and contains($expected))
                ]
                | last // empty
            ' <<<"$last_events"); then
            printf '%s\n' "$matched_text"
            return 0
        fi
        sleep 2
    done

    echo "Timed out waiting for ${expected@Q} in chat output for run ${run_id}" >&2
    echo "Last chat events: ${last_events}" >&2
    return 1
}

runner_e2e_wait_for_active_chat_text() {
    local thread_id="$1"
    local run_id="$2"
    local expected="$3"
    local timeout_seconds="${4:-90}"
    local started_at=$SECONDS
    local last_events='{}'
    local matched_text=""
    local run_status=""

    while ((SECONDS - started_at < timeout_seconds)); do
        if last_events=$(runner_chat_event_rows "$thread_id" 2>&1); then
            if matched_text=$(jq -er --arg runId "$run_id" --arg expected "$expected" '
                [
                    .rows[]?
                    | select(.eventType == "output.message" and .runId == $runId)
                    | .payload.content
                    | select(type == "string" and contains($expected))
                ]
                | last // empty
            ' <<<"$last_events"); then
                printf '%s\n' "$matched_text"
                return 0
            fi

            run_status="$(_runner_terminal_status_from_events "$last_events" "$run_id")"
            case "$run_status" in
                completed|failed|timeout|cancelled)
                    echo "Run ${run_id} reached terminal status ${run_status@Q} before ${expected@Q} was visible" >&2
                    echo "Last chat events: ${last_events}" >&2
                    return 1
                    ;;
            esac
        fi
        sleep 2
    done

    echo "Timed out waiting for active-run ${expected@Q} in chat events for run ${run_id}" >&2
    echo "Last chat events: ${last_events}" >&2
    return 1
}

runner_e2e_wait_for_firewall_log() {
    local run_id="$1"
    local firewall_name="$2"
    local host="$3"
    local expected_secrets="$4"
    local expected_url_rewrite="${5:-ignore}"
    local timeout_seconds="${6:-90}"
    local method="${7:-}" url="${8:-}"
    local started_at=$SECONDS
    local deadline=$((started_at + timeout_seconds))
    local remaining logs outcome
    local attempts=0 read_errors=0 timeouts=0 last_read_exit=0 empty=0 nonmatching=0
    local reason="no matching event"

    while true; do
        remaining=$((deadline - SECONDS))
        ((remaining > 0)) || break
        ((attempts += 1))
        if logs=$(runner_e2e_network_logs "$run_id" "$remaining" 2>/dev/null); then
            outcome=$(jq -er \
                --arg firewallName "$firewall_name" \
                --arg host "$host" \
                --arg method "$method" --arg url "$url" \
                --arg expectedUrlRewrite "$expected_url_rewrite" \
                --argjson expectedSecrets "$expected_secrets" '
                    def requested:
                        .firewall_name == $firewallName and
                        .host == $host and
                        ($method == "" or .method == $method) and
                        ($url == "" or .url == $url);
                    def authorized:
                        .action == "ALLOW" and .firewall_error == null and
                        (.auth_resolved_secrets | type == "array" and
                            sort == ($expectedSecrets | sort)) and
                        ($expectedUrlRewrite == "ignore" or
                            .auth_url_rewrite == ($expectedUrlRewrite == "true"));
                    if length == 0 then "empty"
                    elif any(.[]; requested and authorized) then "match"
                    elif any(.[]; requested and .firewall_error != null) then "firewall_error"
                    else "nonmatching"
                    end' <<<"$logs") || return 1
            case "$outcome" in
                match)
                    # Other assertions inspect the full batch for credential leaks and wrong hosts.
                    printf '%s\n' "$logs"
                    return 0
                    ;;
                firewall_error) reason="firewall error"; break ;;
                empty) ((empty += 1)) ;;
                nonmatching) ((nonmatching += 1)) ;;
            esac
        else
            last_read_exit=$?
            ((read_errors += 1))
            if ((last_read_exit == 28)); then
                ((timeouts += 1))
            fi
        fi
        remaining=$((deadline - SECONDS))
        ((remaining > 0)) || break
        sleep "$((remaining < 2 ? remaining : 2))"
    done

    if ((read_errors > 0 && read_errors == attempts)); then
        reason="Axiom read failed"
    fi
    echo "Firewall ${firewall_name@Q} on ${host@Q} for run ${run_id}: ${reason}" \
        "elapsed=$((SECONDS - started_at))s attempts=$attempts read_errors=$read_errors" \
        "timeouts=$timeouts last_read_exit=$last_read_exit empty=$empty nonmatching=$nonmatching" >&2
    return 1
}

runner_e2e_wait_for_firewall_transition() {
    local run_id="$1"
    local firewall_name="$2"
    local host="$3"
    local method="$4"
    local url="$5"
    local permission="$6"
    local timeout_seconds="${7:-90}"
    local started_at=$SECONDS
    local last_logs='[]'

    while ((SECONDS - started_at < timeout_seconds)); do
        if last_logs=$(runner_e2e_network_logs "$run_id" 2>&1) &&
            jq -e \
                --arg firewallName "$firewall_name" \
                --arg host "$host" \
                --arg method "$method" \
                --arg url "$url" \
                --arg permission "$permission" '
                    [
                        to_entries[]
                        | select(
                            .value.firewall_name == $firewallName and
                            .value.host == $host and
                            .value.method == $method and
                            .value.url == $url and
                            .value.firewall_permission == $permission
                        )
                    ] as $matching
                    | any($matching[];
                        . as $denied
                        | $denied.value.action == "DENY" and
                            $denied.value.status == 403 and
                            any($matching[];
                                .key > $denied.key and .value.action == "ALLOW"
                            )
                    )
                ' <<<"$last_logs" >/dev/null; then
            printf '%s\n' "$last_logs"
            return 0
        fi
        sleep 2
    done

    echo "Timed out waiting for firewall transition ${firewall_name@Q} on ${url@Q} for run ${run_id}" >&2
    echo "Last network telemetry: ${last_logs}" >&2
    return 1
}

# The mock persists the input before running the shell command. Read the
# native rollout containing this turn, even if Home has other sessions.
runner_e2e_codex_session_probe() {
    local marker="$1"
    printf "python3 - '%s' <<'PY'\n" "$marker"
    cat <<'SCRIPT'
import json, os, pathlib, sys
home = pathlib.Path(os.environ.get("CODEX_HOME") or pathlib.Path.home() / ".codex")
marker = sys.argv[1]
matches = []
for path in (home / "sessions").rglob("*.jsonl"):
    with path.open() as stream:
        header = json.loads(next(stream))
        if any(marker in line for line in stream):
            matches.append(header["payload"]["id"])
session, = matches
print(f"{marker}={session}")
PY
SCRIPT
}

runner_e2e_codex_session_from_output() {
    local response
    response="$(_wait_for_runner_chat_completion "$1" "$2" 30)" || return 1
    runner_e2e_read_codex_session "$response" "$3"
}

runner_e2e_read_codex_session() {
    local line
    while IFS= read -r line; do
        if [[ "$line" =~ ^$2=([0-9a-f-]{36})$ ]]; then
            printf '%s\n' "${BASH_REMATCH[1]}"
            return 0
        fi
    done <<<"$1"
    echo "# Missing Codex session for $2" >&2
    return 1
}
