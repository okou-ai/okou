#!/usr/bin/env bats

load '../../helpers/setup'
load '../../helpers/runner-chat'
load '../../helpers/runner-api'

setup() {
    # Keep MCP admission and firewall assertions independent of real LLM decisions.
    runner_e2e_use_mock_codex_profile
    runner_e2e_require_environment
    runner_e2e_setup_test
}

teardown() {
    runner_e2e_teardown_test taaft-mcp
}

@test "runner admits builtin no-auth MCP connector and allows Streamable HTTP traffic" {
    local mcp_endpoint="https://theresanaiforthat.com/mcp/"

    run runner_e2e_connect_no_auth_connector \
        taaft-mcp \
        none
    echo "$output"
    assert_success
    CONNECTOR_ACCOUNT_ID=$(jq -er \
        '.connectionId | select(type == "string" and length > 0)' \
        <<<"$output")

    run runner_api_curl \
        "/api/connector-accounts/${CONNECTOR_ACCOUNT_ID}?kind=builtin&connectorSlug=taaft-mcp"
    echo "$output"
    assert_success
    run jq -e '
        .connectionStatus == "connected" and
        .reconnectReason == null and
        .missingRequiredFields == [] and
        .configuredFieldKeys == []
    ' <<<"$output"
    assert_success

    local prompt
    prompt=$(cat <<'EOF'
set -euo pipefail
mcp_list=$(okou mcp list --json)
printf '%s\n' "$mcp_list"
listed_connection_id=$(jq -er \
    --arg connectionId '__CONNECTION_ID__' \
    --arg endpoint '__MCP_ENDPOINT__' '
        .connectors[]
        | select(
            .slug == "taaft-mcp" and
            .target == {kind: "builtin", connectorSlug: "taaft-mcp"} and
            .connectionId == $connectionId and
            .transport == "streamable-http" and
            .endpoint == $endpoint and
            .runtimeAvailable == true and
            .connectionStatus == "connected" and
            .reconnectReason == null and
            .missingRequiredFields == [] and
            .configuredFieldKeys == []
        )
        | .connectionId
    ' <<<"$mcp_list")
printf 'TAAFT_MCP_LIST_CONNECTION_ID=%s\n' "$listed_connection_id"

diagnostic=$(okou connector check \
    --url '__MCP_ENDPOINT__' \
    --method POST \
    --connector builtin:taaft-mcp \
    --json)
printf '%s\n' "$diagnostic"
checked_connection_id=$(jq -er \
    --arg connectionId '__CONNECTION_ID__' '
        select(
            .context == "run" and
            .diagnostic.outcome == "resolved" and
            .diagnostic.run.status == "configured" and
            .connector.target == {kind: "builtin", connectorSlug: "taaft-mcp"} and
            .account.state == "available" and
            .account.connectionId == $connectionId and
            .allowedInChat == true
        )
        | .account.connectionId
    ' <<<"$diagnostic")
printf 'TAAFT_MCP_CHECK_CONNECTION_ID=%s\n' "$checked_connection_id"

# The third-party MCP server may rate-limit shared outbound IPs, so do not
# treat its response code or body as the test oracle. Bound stalled responses
# while still outliving the proxy's 10-second auth deadline.
mcp_status=0
timeout 20 okou mcp list-tools taaft-mcp --json >/dev/null || mcp_status=$?
printf 'TAAFT_MCP_REQUEST_SENT=%s\n' "$mcp_status"
EOF
)
    prompt="${prompt//__CONNECTION_ID__/$CONNECTOR_ACCOUNT_ID}"
    prompt="${prompt//__MCP_ENDPOINT__/$mcp_endpoint}"

    run runner_e2e_start_mock_shell_chat_run "$prompt"
    echo "$output"
    assert_success
    RUN_ID=$(jq -er '.runId | select(type == "string" and length > 0)' <<<"$output")
    THREAD_ID=$(jq -er '.threadId | select(type == "string" and length > 0)' <<<"$output")

    run runner_wait_for_run "$RUN_ID" 180
    echo "$output"
    assert_success

    run runner_e2e_wait_for_chat_text \
        "$THREAD_ID" \
        "$RUN_ID" \
        TAAFT_MCP_REQUEST_SENT=
    echo "$output"
    assert_success
    assert_output --partial "TAAFT_MCP_LIST_CONNECTION_ID=${CONNECTOR_ACCOUNT_ID}"
    assert_output --partial "TAAFT_MCP_CHECK_CONNECTION_ID=${CONNECTOR_ACCOUNT_ID}"

    run runner_e2e_wait_for_firewall_log \
        "$RUN_ID" \
        taaft-mcp \
        theresanaiforthat.com \
        '[]' \
        ignore 90 POST "$mcp_endpoint"
    assert_success
}
