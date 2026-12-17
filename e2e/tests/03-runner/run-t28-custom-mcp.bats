#!/usr/bin/env bats

load '../../helpers/setup'
load '../../helpers/runner-chat'
load '../../helpers/runner-api'

setup() {
    # Keep MCP firewall/account assertions independent of real LLM shell decisions.
    runner_e2e_use_mock_codex_profile
    runner_e2e_require_environment
    runner_e2e_setup_test
    CUSTOM_CONNECTOR_ID=""
}

teardown() {
    runner_e2e_teardown_test
    if [[ -n "${CUSTOM_CONNECTOR_ID:-}" ]]; then
        runner_api_curl "/api/custom-connectors/${CUSTOM_CONNECTOR_ID}" \
            -X DELETE \
            >/dev/null 2>&1 || true
    fi
}

@test "runner resolves custom MCP connector credentials for Streamable HTTP traffic" {
    # Parallel 03-runner shards use example.com and example.org; example.net stays isolated.
    local mcp_endpoint="https://example.net/mcp"
    local connector_slug="_runner-mcp-${TEST_ID}"
    local connector_payload
    connector_payload=$(jq -nc \
        --arg slug "$connector_slug" \
        --arg endpoint "$mcp_endpoint" \
        '{
            slug: $slug,
            kind: "mcp",
            displayName: "Runner MCP Probe",
            transport: "streamable-http",
            endpoint: $endpoint,
            fields: [{
                key: "probe_secret",
                label: "Probe secret",
                kind: "secret",
                required: true
            }],
            headerInjections: [{
                name: "X-Okou-Custom-Mcp-Probe",
                valueTemplate: "{{secrets.probe_secret}}"
            }],
            queryInjections: [],
            authMode: "manual"
        }')
    run runner_api_curl "/api/custom-connectors" \
        -X POST \
        -d "$connector_payload"
    echo "$output"
    assert_success
    local public_surfaces="$output"$'\n'
    CUSTOM_CONNECTOR_ID=$(jq -er \
        '.id | select(type == "string" and length > 0)' \
        <<<"$output")

    local probe_secret
    probe_secret="e2e-custom-mcp-$(_runner_uuid)"
    local values_payload
    values_payload=$(jq -nc \
        --arg secret "$probe_secret" \
        '{
            account: {intent: "add"},
            values: [{key: "probe_secret", kind: "secret", value: $secret}]
        }')
    run runner_api_curl \
        "/api/custom-connectors/${CUSTOM_CONNECTOR_ID}/values" \
        -X PUT \
        -d "$values_payload"
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'
    local connection_id
    connection_id=$(jq -er \
        '.connectionId | select(type == "string" and length > 0)' \
        <<<"$output")

    run runner_api_curl \
        "/api/connector-accounts/${connection_id}?kind=custom&customConnectorId=${CUSTOM_CONNECTOR_ID}"
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'
    run jq -e '
        .connectionStatus == "connected" and
        .reconnectReason == null and
        .missingRequiredFields == [] and
        .configuredFieldKeys == ["probe_secret"]
    ' <<<"$output"
    assert_success

    local prompt
    prompt=$(cat <<'EOF'
set -euo pipefail
mcp_list=$(okou mcp list --json)
printf '%s\n' "$mcp_list"
listed_connection_id=$(jq -er \
    --arg slug '__CONNECTOR_SLUG__' \
    --arg connectorId '__CUSTOM_CONNECTOR_ID__' \
    --arg connectionId '__CONNECTION_ID__' \
    --arg endpoint '__MCP_ENDPOINT__' '
        .connectors[]
        | select(
            .slug == $slug and
            .target == {kind: "custom", customConnectorId: $connectorId} and
            .connectionId == $connectionId and
            .transport == "streamable-http" and
            .endpoint == $endpoint and
            .runtimeAvailable == true and
            .connectionStatus == "connected" and
            .reconnectReason == null and
            .missingRequiredFields == [] and
            .configuredFieldKeys == ["probe_secret"]
        )
        | .connectionId
    ' <<<"$mcp_list")
printf 'CUSTOM_MCP_CONNECTION_ID=%s\n' "$listed_connection_id"

# The public documentation host is a sink, not an MCP server. Its HTTP status
# is outside this test's contract; bound stalled responses while outliving the
# proxy's 10-second auth deadline.
mcp_status=0
timeout 20 okou mcp list-tools '__CONNECTOR_SLUG__' --json >/dev/null || mcp_status=$?
printf 'CUSTOM_MCP_REQUEST_SENT=%s\n' "$mcp_status"
EOF
)
    prompt="${prompt//__CONNECTOR_SLUG__/$connector_slug}"
    prompt="${prompt//__CUSTOM_CONNECTOR_ID__/$CUSTOM_CONNECTOR_ID}"
    prompt="${prompt//__CONNECTION_ID__/$connection_id}"
    prompt="${prompt//__MCP_ENDPOINT__/$mcp_endpoint}"

    run runner_e2e_start_mock_shell_chat_run "$prompt"
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'
    RUN_ID=$(jq -er \
        '.runId | select(type == "string" and length > 0)' \
        <<<"$output")
    THREAD_ID=$(jq -er \
        '.threadId | select(type == "string" and length > 0)' \
        <<<"$output")

    run runner_wait_for_run "$RUN_ID" 180
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'

    run runner_e2e_wait_for_chat_text \
        "$THREAD_ID" \
        "$RUN_ID" \
        CUSTOM_MCP_REQUEST_SENT=
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'
    assert_output --partial "CUSTOM_MCP_CONNECTION_ID=${connection_id}"

    local compact_connector_id="${CUSTOM_CONNECTOR_ID//-/}"
    local firewall_name="custom_connector_${compact_connector_id}"
    local secret_key="CUSTOM_${compact_connector_id}_S_PROBE_SECRET"
    local expected_secrets
    expected_secrets=$(jq -nc --arg secretKey "$secret_key" '[$secretKey]')
    run runner_e2e_wait_for_firewall_log \
        "$RUN_ID" \
        "$firewall_name" \
        example.net \
        "$expected_secrets" \
        ignore 90 POST "$mcp_endpoint"
    assert_success
    public_surfaces+="$output"$'\n'

    run runner_chat_event_rows "$THREAD_ID"
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'

    if [[ "$public_surfaces" == *"$probe_secret"* ]]; then
        fail "raw custom MCP connector credential appeared in a public runner surface"
    fi
}

@test "runner resolves an exact custom MCP connector account on thread continuation" {
    local mcp_endpoint="https://example.net/mcp/account"
    local connector_slug="_runner-mcp-acct-${TEST_ID}"
    local connector_payload
    connector_payload=$(jq -nc \
        --arg slug "$connector_slug" \
        --arg endpoint "$mcp_endpoint" \
        '{
            slug: $slug,
            kind: "mcp",
            displayName: "Runner MCP Account Probe",
            transport: "streamable-http",
            endpoint: $endpoint,
            fields: [{
                key: "probe_secret",
                label: "Probe secret",
                kind: "secret",
                required: true
            }],
            headerInjections: [{
                name: "X-Okou-Custom-Mcp-Account-Probe",
                valueTemplate: "{{secrets.probe_secret}}"
            }],
            queryInjections: [],
            authMode: "manual"
        }')
    run runner_api_curl "/api/custom-connectors" \
        -X POST \
        -d "$connector_payload"
    echo "$output"
    assert_success
    local public_surfaces="$output"$'\n'
    CUSTOM_CONNECTOR_ID=$(jq -er \
        '.id | select(type == "string" and length > 0)' \
        <<<"$output")

    local default_secret selected_secret
    default_secret="e2e-custom-mcp-default-$(_runner_uuid)"
    selected_secret="e2e-custom-mcp-selected-$(_runner_uuid)"

    local default_values_payload
    default_values_payload=$(jq -nc \
        --arg secret "$default_secret" \
        '{
            account: {intent: "add", displayName: "Default MCP account"},
            values: [{key: "probe_secret", kind: "secret", value: $secret}]
        }')
    run runner_api_curl \
        "/api/custom-connectors/${CUSTOM_CONNECTOR_ID}/values" \
        -X PUT \
        -d "$default_values_payload"
    echo "$output"
    assert_success
    local default_account_response="$output"
    public_surfaces+="$default_account_response"$'\n'
    local default_connection_id
    default_connection_id=$(jq -er \
        '.connectionId | select(type == "string" and length > 0)' \
        <<<"$default_account_response")

    local selected_values_payload
    selected_values_payload=$(jq -nc \
        --arg secret "$selected_secret" \
        '{
            account: {intent: "add", displayName: "Selected MCP account"},
            values: [{key: "probe_secret", kind: "secret", value: $secret}]
        }')
    run runner_api_curl \
        "/api/custom-connectors/${CUSTOM_CONNECTOR_ID}/values" \
        -X PUT \
        -d "$selected_values_payload"
    echo "$output"
    assert_success
    local selected_account_response="$output"
    public_surfaces+="$selected_account_response"$'\n'
    local selected_connection_id
    selected_connection_id=$(jq -er \
        '.connectionId | select(type == "string" and length > 0)' \
        <<<"$selected_account_response")
    [[ "$selected_connection_id" != "$default_connection_id" ]]

    run runner_api_curl \
        "/api/connector-accounts/connections?kind=custom&customConnectorId=${CUSTOM_CONNECTOR_ID}&limit=100"
    echo "$output"
    assert_success
    local accounts_response="$output"
    public_surfaces+="$accounts_response"$'\n'
    run jq -e \
        --arg customConnectorId "$CUSTOM_CONNECTOR_ID" \
        --arg defaultConnectionId "$default_connection_id" \
        --arg selectedConnectionId "$selected_connection_id" '
            .nextCursor == null and
            (.connections | length) == 2 and
            any(.connections[];
                .id == $defaultConnectionId and
                .target == {
                    kind: "custom",
                    customConnectorId: $customConnectorId
                } and
                .displayName == "Default MCP account" and
                .isDefault == true and
                .connectionStatus == "connected" and
                .reconnectReason == null and
                .missingRequiredFields == [] and
                .configuredFieldKeys == ["probe_secret"]
            ) and
            any(.connections[];
                .id == $selectedConnectionId and
                .target == {
                    kind: "custom",
                    customConnectorId: $customConnectorId
                } and
                .displayName == "Selected MCP account" and
                .isDefault == false and
                .connectionStatus == "connected" and
                .reconnectReason == null and
                .missingRequiredFields == [] and
                .configuredFieldKeys == ["probe_secret"]
            )
        ' <<<"$accounts_response"
    echo "$output"
    assert_success

    local account_probe_template
    account_probe_template=$(cat <<'EOF'
set -euo pipefail
mcp_list=$(okou mcp list --json)
printf '%s\n' "$mcp_list"
listed_connection_id=$(jq -er \
    --arg slug '__CONNECTOR_SLUG__' \
    --arg connectorId '__CUSTOM_CONNECTOR_ID__' \
    --arg endpoint '__MCP_ENDPOINT__' '
        .connectors[]
        | select(
            .slug == $slug and
            .target == {kind: "custom", customConnectorId: $connectorId} and
            .transport == "streamable-http" and
            .endpoint == $endpoint and
            .runtimeAvailable == true and
            .connectionStatus == "connected"
        )
        | .connectionId
        | select(type == "string" and length > 0)
    ' <<<"$mcp_list")
printf 'CUSTOM_MCP_LIST_CONNECTION_ID=%s\n' "$listed_connection_id"

diagnostic=$(okou connector check \
    --url '__MCP_ENDPOINT__' \
    --method POST \
    --connector 'custom:__CUSTOM_CONNECTOR_ID__' \
    --json)
printf '%s\n' "$diagnostic"
checked_connection_id=$(jq -er --arg connectorId '__CUSTOM_CONNECTOR_ID__' '
    select(
        .context == "run" and
        .diagnostic.outcome == "resolved" and
        .diagnostic.run.status == "configured" and
        .connector.target == {kind: "custom", customConnectorId: $connectorId} and
        .account.state == "available" and
        .allowedInChat == true
    )
    | .account.connectionId
    | select(type == "string" and length > 0)
' <<<"$diagnostic")
printf 'CUSTOM_MCP_CHECK_CONNECTION_ID=%s\n' "$checked_connection_id"
[[ "$listed_connection_id" == "$checked_connection_id" ]]

mcp_status=0
timeout 20 okou mcp list-tools '__CONNECTOR_SLUG__' --json >/dev/null || mcp_status=$?
printf 'CUSTOM_MCP_REQUEST_SENT=%s\n' "$mcp_status"
EOF
)
    account_probe_template="${account_probe_template//__CONNECTOR_SLUG__/$connector_slug}"
    account_probe_template="${account_probe_template//__CUSTOM_CONNECTOR_ID__/$CUSTOM_CONNECTOR_ID}"
    account_probe_template="${account_probe_template//__MCP_ENDPOINT__/$mcp_endpoint}"

    local default_marker="CUSTOM_MCP_DEFAULT_ACCOUNT_${TEST_ID}"
    local default_switch_step
    default_switch_step=$(cat <<EOF
switch_output=\$(okou connector account switch \
    'custom:${CUSTOM_CONNECTOR_ID}' \
    --connection-id '${selected_connection_id}' \
    --json)
printf '%s\n' "\$switch_output"
jq -e \
    --arg connectorId '${CUSTOM_CONNECTOR_ID}' \
    --arg connectionId '${selected_connection_id}' '
        .context == "run" and
        .selected == true and
        .connectionId == \$connectionId and
        .target == {
            kind: "custom",
            customConnectorId: \$connectorId
        }
    ' <<<"\$switch_output" >/dev/null
printf 'CUSTOM_MCP_SWITCHED_TO=%s\n' '${selected_connection_id}'
printf '%s\n' '${default_marker}'
EOF
)
    local default_prompt="${account_probe_template}"$'\n'"${default_switch_step}"
    run runner_e2e_start_mock_shell_chat_run "$default_prompt"
    echo "$output"
    assert_success
    local first_send_response="$output"
    public_surfaces+="$first_send_response"$'\n'
    local first_run_id
    first_run_id=$(jq -er \
        '.runId | select(type == "string" and length > 0)' \
        <<<"$first_send_response")
    RUN_ID="$first_run_id"
    THREAD_ID=$(jq -er \
        '.threadId | select(type == "string" and length > 0)' \
        <<<"$first_send_response")

    run runner_wait_for_run "$first_run_id" 180
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'

    run runner_e2e_wait_for_chat_text \
        "$THREAD_ID" \
        "$first_run_id" \
        "$default_marker"
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'
    assert_output --partial "CUSTOM_MCP_LIST_CONNECTION_ID=${default_connection_id}"
    assert_output --partial "CUSTOM_MCP_CHECK_CONNECTION_ID=${default_connection_id}"
    refute_output --partial "CUSTOM_MCP_LIST_CONNECTION_ID=${selected_connection_id}"
    assert_output --partial "CUSTOM_MCP_SWITCHED_TO=${selected_connection_id}"

    local compact_connector_id="${CUSTOM_CONNECTOR_ID//-/}"
    local firewall_name="custom_connector_${compact_connector_id}"
    local secret_key="CUSTOM_${compact_connector_id}_S_PROBE_SECRET"
    local expected_secrets
    expected_secrets=$(jq -nc --arg secretKey "$secret_key" '[$secretKey]')
    run runner_e2e_wait_for_firewall_log \
        "$first_run_id" \
        "$firewall_name" \
        example.net \
        "$expected_secrets" \
        ignore 90 POST "$mcp_endpoint"
    assert_success
    public_surfaces+="$output"$'\n'

    local selected_marker="CUSTOM_MCP_SELECTED_ACCOUNT_${TEST_ID}"
    local selected_prompt="${account_probe_template}"$'\n'"printf '%s\n' '${selected_marker}'"
    run runner_e2e_continue_chat_run \
        "$THREAD_ID" \
        "$selected_prompt"
    echo "$output"
    assert_success
    local selected_send_response="$output"
    public_surfaces+="$selected_send_response"$'\n'
    run jq -e \
        --arg threadId "$THREAD_ID" \
        --arg firstRunId "$first_run_id" '
            .threadId == $threadId and
            (.runId | type == "string" and length > 0) and
            .runId != $firstRunId
        ' <<<"$selected_send_response"
    echo "$output"
    assert_success
    RUN_ID=$(jq -er '.runId' <<<"$selected_send_response")

    run runner_wait_for_run "$RUN_ID" 180
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'

    run runner_e2e_wait_for_chat_text \
        "$THREAD_ID" \
        "$RUN_ID" \
        "$selected_marker"
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'
    assert_output --partial "CUSTOM_MCP_LIST_CONNECTION_ID=${selected_connection_id}"
    assert_output --partial "CUSTOM_MCP_CHECK_CONNECTION_ID=${selected_connection_id}"
    refute_output --partial "CUSTOM_MCP_LIST_CONNECTION_ID=${default_connection_id}"

    run runner_e2e_wait_for_firewall_log \
        "$RUN_ID" \
        "$firewall_name" \
        example.net \
        "$expected_secrets" \
        ignore 90 POST "$mcp_endpoint"
    assert_success
    public_surfaces+="$output"$'\n'

    run runner_chat_event_rows "$THREAD_ID"
    echo "$output"
    assert_success
    public_surfaces+="$output"$'\n'

    local raw_secret
    for raw_secret in "$default_secret" "$selected_secret"; do
        if [[ "$public_surfaces" == *"$raw_secret"* ]]; then
            fail "raw custom MCP connector credential appeared in a public runner surface"
        fi
    done
}
