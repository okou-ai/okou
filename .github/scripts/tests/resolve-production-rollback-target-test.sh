#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
script="${repo_root}/.github/scripts/release/resolve-production-rollback-target.sh"
tmp_dir="$(mktemp -d)"
case_pids=()
case_logs=()
cleanup() {
  if (( ${#case_pids[@]} > 0 )); then
    kill "${case_pids[@]}" 2>/dev/null || true
    wait "${case_pids[@]}" 2>/dev/null || true
  fi
  rm -rf "$tmp_dir"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
fake_bin="${tmp_dir}/bin"
mkdir -p "$fake_bin"

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

target_commit=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
model_provider_placeholder_reader_floor=$(<"${repo_root}/.github/rollback-floors/model-provider-placeholder-reader")
connector_resource_split_floor=$(<"${repo_root}/.github/rollback-floors/connector-resource-split")
retired_billing_issuance_floor=$(<"${repo_root}/.github/rollback-floors/retired-billing-issuance")
pi_codex_writer_retired_floor=$(<"${repo_root}/.github/rollback-floors/pi-codex-writer-retired")
pi_route_class_reader_retired_floor=$(<"${repo_root}/.github/rollback-floors/pi-route-class-reader-retired")
antigravity_member_profiles_floor=$(<"${repo_root}/.github/rollback-floors/antigravity-member-profiles-independent-api")
remote_shell_command_tables_floor=$(<"${repo_root}/.github/rollback-floors/remote-shell-command-tables-independent-api")
active_agent_runs_only_floor=$(<"${repo_root}/.github/rollback-floors/active-agent-runs-only-api")
run_history_tables_dropped_floor=$(<"${repo_root}/.github/rollback-floors/run-history-tables-dropped-api")
active_run_retired_columns_dropped_floor=$(<"${repo_root}/.github/rollback-floors/active-run-retired-columns-dropped-api")
invitation_attempt_storage_floor=$(<"${repo_root}/.github/rollback-floors/invitation-attempt-storage-independent-api")
run_built_in_admissions_floor=$(<"${repo_root}/.github/rollback-floors/run-built-in-admissions-independent-api")
chat_event_v9_release_2_floor=$(<"${repo_root}/.github/rollback-floors/chat-event-v9-release-2-api")
ios_live_activities_floor=$(<"${repo_root}/.github/rollback-floors/ios-live-activities-independent-api")
chat_thread_remote_toggles_floor=$(<"${repo_root}/.github/rollback-floors/chat-thread-remote-toggles-independent-api")
chat_thread_legacy_columns_floor=$(<"${repo_root}/.github/rollback-floors/chat-thread-legacy-columns-independent-api")
chat_thread_framework_session_floor=$(<"${repo_root}/.github/rollback-floors/chat-thread-framework-session-retired-api")
billing_ledger_agent_runs_floor=$(<"${repo_root}/.github/rollback-floors/billing-ledger-agent-runs-independent-api")
decoded_storage_reader_floor=$(<"${repo_root}/.github/rollback-floors/decoded-storage-capacity-reader")
run_events_columns_independent_api=$(<"${repo_root}/.github/rollback-floors/run-events-columns-independent-api")
runner_firewall_catalog_get_floor=$(<"${repo_root}/.github/rollback-floors/runner-firewall-catalog-get")
retired_remote_storage_floor=$(<"${repo_root}/.github/rollback-floors/retired-remote-storage")
legacy_remote_auth_retired_api_floor=$(<"${repo_root}/.github/rollback-floors/legacy-remote-auth-retired-api")
runner_browser_rpc_floor=$(<"${repo_root}/.github/rollback-floors/runner-browser-rpc")
antigravity_guest_auth_floor=$(<"${repo_root}/.github/rollback-floors/antigravity-guest-auth-synthesis")
run_events_floor=$(<"${repo_root}/.github/rollback-floors/run-events-release-1")
sandbox_lease_floor=$(<"${repo_root}/.github/rollback-floors/sandbox-lease-independent-api")
api_task_floor=$(<"${repo_root}/.github/rollback-floors/api-task-retirement")
remote_directory_api_floor=$(<"${repo_root}/.github/rollback-floors/remote-directory-kinds-api")
thread_nodes_runner_floor=$(<"${repo_root}/.github/rollback-floors/thread-nodes-runner")
node_v3_callers=$(<"${repo_root}/.github/rollback-floors/node-v3-callers-runner")
node_v3_hosts_floor=$(<"${repo_root}/.github/rollback-floors/node-v3-hosts")
node_tunnel_v2_floor=$(<"${repo_root}/.github/rollback-floors/node-tunnel-v2")
data_router_response_id_floor=$(<"${repo_root}/.github/rollback-floors/data-router-response-id")
connector_diagnostic_targets_floor=$(<"${repo_root}/.github/rollback-floors/connector-diagnostic-targets")
desktop_manifest_r2_reader_floor=$(<"${repo_root}/.github/rollback-floors/desktop-manifest-r2-reader")
data_router_stateless_mcp_api_floor=$(<"${repo_root}/.github/rollback-floors/data-router-stateless-mcp-api")
official_workflow_bundle_reader_floor=$(<"${repo_root}/.github/rollback-floors/official-workflow-bundle-reader")
registry_archive_reader_floor=$(<"${repo_root}/.github/rollback-floors/registry-archive-reader")
startup_inputs_floor=$(<"${repo_root}/.github/rollback-floors/startup-inputs")
template_guidance_bundle_reader_floor=$(<"${repo_root}/.github/rollback-floors/template-guidance-bundle-reader")
template_guidance_bundle_writer_floor=$(<"${repo_root}/.github/rollback-floors/template-guidance-bundle-writer")
content_bundle_reference_api_floor=$(<"${repo_root}/.github/rollback-floors/content-bundle-reference-only-api")
home_cache_capacity_reader_floor=$(<"${repo_root}/.github/rollback-floors/home-cache-capacity-reader")
home_cache_slim_metadata_reader_floor=$(<"${repo_root}/.github/rollback-floors/home-cache-slim-metadata-reader")
member_memory_protocol_floor=$(<"${repo_root}/.github/rollback-floors/member-memory-dual-writer")
later_feedback_floor=$(<"${repo_root}/.github/rollback-floors/suggestion-later-feedback")
widget_push_columns_floor=$(<"${repo_root}/.github/rollback-floors/ios-widget-push-columns-independent-api")
agent_connector_schema_floor=$(<"${repo_root}/.github/rollback-floors/agent-connector-schema-independent-api")
agent_api_profile_floor=$(<"${repo_root}/.github/rollback-floors/agent-api-profile-independent-api")
connector_skill_view_floor=$(<"${repo_root}/.github/rollback-floors/custom-connector-skill-publication-view-independent-api")
member_connector_policy_floor=$(<"${repo_root}/.github/rollback-floors/member-connector-account-policy")
optional_storage_mount_path_floor=$(<"${repo_root}/.github/rollback-floors/optional-storage-mount-path-completion-reader")
feishu_active_installation_api_floor=$(<"${repo_root}/.github/rollback-floors/feishu-active-installation-api")
artifact_url_scanner_floor=$(<"${repo_root}/.github/rollback-floors/artifact-url-scanner-api")
campaign_tables_dropped_floor=$(<"${repo_root}/.github/rollback-floors/campaign-tables-dropped-api")
phone_use_independent_floor=$(<"${repo_root}/.github/rollback-floors/phone-use-independent-api")
shared_subscription_usage_floor=$(<"${repo_root}/.github/rollback-floors/shared-subscription-usage-api")

cat >"${fake_bin}/git" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [ -n "${MOCK_BOUNDARY_FD:-}" ]; then printf 'git %s\n' "$*" >&7; else printf 'git %s\n' "$*" >>"$MOCK_BOUNDARY_LOG"; fi
case "${1:-}" in
  fetch|cat-file) exit 0 ;;
  for-each-ref)
    if [[ "$*" != *refs/tags/api-v* ]]; then exit 1; fi
    if (( ${MOCK_PROACTIVE_READER_RELEASES:-2} >= 1 )); then echo aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa; fi
    if (( ${MOCK_PROACTIVE_READER_RELEASES:-2} >= 2 )); then echo bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb; fi
    ;;
  merge-base)
    case "${3:-}" in
      "facefeedfacefeedfacefeedfacefeedfacefeed")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_WORKFLOW_TASK_FACT_READER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_WORKFLOW_TASK_FACT_READER_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "${MOCK_CONNECTOR_IDENTITY_PREPARATION_COMMIT-c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3}")
        [ "${MOCK_CONNECTOR_IDENTITY_PREPARATION_VALID:-1}" = "1" ]
        ;;
      "a149a149a149a149a149a149a149a149a149a149")
        [ "${MOCK_PROACTIVE_HISTORY_READER_VALID:-1}" = "1" ]
        ;;
      "eddbe0f4edae253b6a9240e0f312f25b36acad5b")
        if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_STAFF_SINGLE_AGENT_RUNNER_VALID:-1}" = "1" ]
        else
          [ "${MOCK_STAFF_SINGLE_AGENT_API_VALID:-1}" = "1" ]
        fi
        ;;
      "${MOCK_WORKFLOW_PUBLICATION_BRIDGE_COMMIT-c11cc11cc11cc11cc11cc11cc11cc11cc11cc11c}")
        [ "${MOCK_WORKFLOW_PUBLICATION_BRIDGE_VALID:-1}" = "1" ]
        ;;
      "${MOCK_TASK_LINK_GRANTS_COMMIT-ab91ab91ab91ab91ab91ab91ab91ab91ab91ab91}")
        [ "${MOCK_TASK_LINK_GRANTS_VALID:-1}" = "1" ]
        ;;
      "deadc0dedeadc0dedeadc0dedeadc0dedeadc0de")
        [ "${MOCK_SINGLE_CHARACTER_SKILL_CAPABILITY_FREE_API_VALID:-1}" = "1" ]
        ;;
      "f00df00df00df00df00df00df00df00df00df00d")
        [ "${MOCK_SINGLE_CHARACTER_SKILL_API_VALID:-1}" = "1" ]
        ;;
      "beefbeefbeefbeefbeefbeefbeefbeefbeefbeef")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_SINGLE_CHARACTER_SKILL_RUNNER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_SINGLE_CHARACTER_SKILL_RUNNER_VALID:-1}" = "1" ]
        fi
        ;;
      "7474747474747474747474747474747474747474")
        [ "${MOCK_CONNECTOR_SKILL_BUNDLE_CLAIMS_VALID:-1}" = "1" ]
        ;;
      "$MOCK_BUILT_IN_SKILL_CATALOG_API_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_BUILT_IN_SKILL_CATALOG_API_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_BUILT_IN_SKILL_CATALOG_API_VALID:-1}" = "1" ]
        fi
        ;;
      "7373737373737373737373737373737373737373")
        [ "${MOCK_SEED_SKILL_BUNDLE_ONLY_API_VALID:-1}" = "1" ]
        ;;
      "7676767676767676767676767676767676767676")
        [ "${MOCK_VERCEL_OAUTH_V2_API_VALID:-1}" = "1" ]
        ;;
      "e7a1b2c3d4e5f60718293a4b5c6d7e8f9a0b1c2d")
        [ "${MOCK_AGENT_RUN_CALLBACKS_CONTRACTION_VALID:-1}" = "1" ]
        ;;
      "$MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_STARTUP_INPUTS_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_STARTUP_INPUTS_ON_MAIN:-1}" = "1" ] ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_STARTUP_INPUTS_RUNNER_VALID:-1}" = "1" ] ;;
          *) [ "${MOCK_STARTUP_INPUTS_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_FLOOR" | "6363636363636363636363636363636363636363")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_ON_MAIN:-1}" = "1" ]
        elif [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_RUNNER_VALID:-1}" = "1" ]
        else
          [ "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_API_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_REGISTRY_ARCHIVE_READER_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_REGISTRY_ARCHIVE_READER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_REGISTRY_ARCHIVE_READER_VALID:-1}" = "1" ]
        fi
        ;;
      "6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e")
        [ "${MOCK_TEAMS_UPLOAD_V2_CLI_VALID:-1}" = "1" ]
        ;;
      "c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8")
        [ "${MOCK_RUNNER_DIRECT_DEBUG_AXIOM_VALID:-1}" = "1" ]
        ;;
      "7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d")
        [ "${MOCK_TEAMS_IDENTITY_PREPARATION_VALID:-1}" = "1" ]
        ;;
      "$MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_VALID:-1}" = "1" ]
        fi
        ;;
      "046a7bac03cc5f5a94cc67394756f69be2eaf111")
        [ "${MOCK_MARKETING_SHORT_ADDRESS_WRITER_TARGET_VALID:-1}" = "1" ]
        ;;
      "d1739bed31dcde34fead64d82e54489fda10549f")
        [ "${MOCK_MARKETING_REWARD_OWNERSHIP_TARGET_VALID:-1}" = "1" ]
        ;;
      "ac0609591b2a0a5f159afb50b7561df46a23f6a4")
        [ "${MOCK_CHAT_INDICATORS_CHANGED_PUBLISHER_TARGET_VALID:-1}" = "1" ]
        ;;
      "01d21f7c5857795104c27cd54e724f2ced2d683e")
        [ "${MOCK_IMMUTABLE_DEFAULT_AGENT_WRITER_TARGET_VALID:-1}" = "1" ]
        ;;
      "bcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbc")
        [ "${MOCK_OFFICIAL_WORKFLOW_ARTIFACT_READER_VALID:-1}" = "1" ]
        ;;
      "7171717171717171717171717171717171717171")
        if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_WORKFLOW_ATTACHMENT_RUNNER_VALID:-1}" = "1" ]
        else
          [ "${MOCK_WORKFLOW_ATTACHMENT_API_VALID:-1}" = "1" ]
        fi
        ;;
      "6fd29050029b5a521f75d0500e9876a11649afe6")
        if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_WORKFLOW_DOWNLOAD_RUNNER_VALID:-1}" = "1" ]
        else
          [ "${MOCK_WORKFLOW_DOWNLOAD_API_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_RUN_EVENTS_COLUMNS_INDEPENDENT_API")
        [ "${4:-}" = "origin/main" ] || [ "${MOCK_RUN_EVENTS_COLUMNS_INDEPENDENT_API_VALID:-1}" = "1" ]
        ;;
      "$MOCK_RUNNER_FIREWALL_CATALOG_GET_FLOOR")
        case "${4:-}" in
          origin/main) exit 0 ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_RUNNER_FIREWALL_CATALOG_GET_RUNNER_VALID:-1}" = "1" ] ;;
          *) [ "${MOCK_RUNNER_FIREWALL_CATALOG_GET_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_RETIRED_REMOTE_STORAGE_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_RETIRED_REMOTE_STORAGE_ON_MAIN:-1}" = "1" ] ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_RETIRED_REMOTE_STORAGE_RUNNER_VALID:-1}" = "1" ] ;;
          *) [ "${MOCK_RETIRED_REMOTE_STORAGE_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_ON_MAIN:-1}" = "1" ] ;;
          *) [ "${MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_RUNNER_BROWSER_RPC_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_RUNNER_BROWSER_RPC_ON_MAIN:-1}" = "1" ] ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_RUNNER_BROWSER_RPC_RUNNER_VALID:-1}" = "1" ] ;;
          *) [ "${MOCK_RUNNER_BROWSER_RPC_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_ANTIGRAVITY_GUEST_AUTH_FLOOR")
        [ "${4:-}" != bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb ] ||
          [ "${MOCK_ANTIGRAVITY_GUEST_AUTH_RUNNER_VALID:-1}" = "1" ]
        ;;
      "$MOCK_RUN_EVENTS_FLOOR")
        case "${4:-}" in
          origin/main) exit 0 ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_RUN_EVENTS_RUNNER_VALID:-1}" = "1" ] ;;
          *) [ "${MOCK_RUN_EVENTS_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "abcdeabcdeabcdeabcdeabcdeabcdeabcdeabcde")
        [ "${4:-}" = origin/main ] || [ "${MOCK_THREAD_NODES_GA_API_VALID:-1}" = "1" ]
        ;;
      "a0d1a0d1a0d1a0d1a0d1a0d1a0d1a0d1a0d1a0d1")
        case "${4:-}" in
          origin/main) exit 0 ;;
          "$TARGET_COMMIT") [ "${MOCK_REMOTE_AUDIT_API_VALID:-1}" = "1" ] ;;
          *) exit 1 ;;
        esac
        ;;
      "$MOCK_SANDBOX_LEASE_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_SANDBOX_LEASE_ON_MAIN:-1}" = "1" ] ;;
          *) [ "${MOCK_SANDBOX_LEASE_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_API_TASK_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_API_TASK_ON_MAIN:-1}" = "1" ] ;;
          *) [ "${MOCK_API_TASK_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_REMOTE_DIRECTORY_API_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_REMOTE_DIRECTORY_API_ON_MAIN:-1}" = "1" ] ;;
          "$TARGET_COMMIT") [ "${MOCK_REMOTE_DIRECTORY_API_VALID:-1}" = "1" ] ;;
          *) exit 1 ;;
        esac
        ;;
      "$MOCK_THREAD_NODES_RUNNER_FLOOR")
        [ "${4:-}" = origin/main ] || [ "${MOCK_THREAD_NODES_RUNNER_VALID:-1}" = "1" ]
        ;;
      "3cab3cab3cab3cab3cab3cab3cab3cab3cab3cab")
        case "${4:-}" in
          origin/main) [ "${MOCK_SANDBOX_NETWORK_API_ON_MAIN:-1}" = "1" ] ;;
          *) [ "${MOCK_SANDBOX_NETWORK_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_NODE_V3_CALLERS")
        case "${4:-}" in
          origin/main) [ "${MOCK_NODE_V3_CALLERS_ON_MAIN:-1}" = "1" ] ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_NODE_V3_CALLERS_VALID:-1}" = "1" ] ;;
          *) exit 1 ;;
        esac
        ;;
      "$MOCK_NODE_V3_HOSTS_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_NODE_V3_HOSTS_ON_MAIN:-1}" = "1" ] ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_NODE_V3_HOSTS_RUNNER_VALID:-1}" = "1" ] ;;
          *) [ "${MOCK_NODE_V3_HOSTS_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_NODE_TUNNEL_V2_FLOOR")
        case "${4:-}" in
          origin/main) exit 0 ;;
          bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb) [ "${MOCK_NODE_TUNNEL_V2_RUNNER_VALID:-1}" = "1" ] ;;
          *) [ "${MOCK_NODE_TUNNEL_V2_API_VALID:-1}" = "1" ] ;;
        esac
        ;;
      "$MOCK_DATA_ROUTER_RESPONSE_ID_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_DATA_ROUTER_RESPONSE_ID_ON_MAIN:-1}" = "1" ]
        elif [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_DATA_ROUTER_RESPONSE_ID_RUNNER_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_HOME_CACHE_CAPACITY_READER_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_HOME_CACHE_CAPACITY_READER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_HOME_CACHE_CAPACITY_READER_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_DATA_ROUTER_STATELESS_MCP_API_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_DATA_ROUTER_STATELESS_MCP_API_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_DATA_ROUTER_STATELESS_MCP_API_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_DESKTOP_MANIFEST_R2_READER_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_DESKTOP_MANIFEST_R2_READER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_DESKTOP_MANIFEST_R2_READER_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "${MOCK_DECODED_STORAGE_READER_COMMIT-$MOCK_DECODED_STORAGE_READER_FLOOR}")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_DECODED_STORAGE_READER_ON_MAIN:-1}" = "1" ]
        elif [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_DECODED_STORAGE_READER_RUNNER_VALID:-1}" = "1" ]
        fi
        ;;
      "${MOCK_HOME_CACHE_SLIM_METADATA_READER_COMMIT-$MOCK_HOME_CACHE_SLIM_METADATA_READER_FLOOR}")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_HOME_CACHE_SLIM_METADATA_READER_ON_MAIN:-1}" = "1" ]
        elif [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_HOME_CACHE_SLIM_METADATA_READER_RUNNER_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_RETIRED_BILLING_ISSUANCE_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_RETIRED_BILLING_ISSUANCE_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_RETIRED_BILLING_ISSUANCE_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_PI_CODEX_WRITER_RETIRED_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_PI_CODEX_WRITER_RETIRED_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_PI_CODEX_WRITER_RETIRED_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_PI_ROUTE_CLASS_READER_RETIRED_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_PI_ROUTE_CLASS_READER_RETIRED_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_PI_ROUTE_CLASS_READER_RETIRED_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_ANTIGRAVITY_MEMBER_PROFILES_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_ANTIGRAVITY_MEMBER_PROFILES_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_ANTIGRAVITY_MEMBER_PROFILES_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_REMOTE_SHELL_COMMAND_TABLES_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_REMOTE_SHELL_COMMAND_TABLES_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_REMOTE_SHELL_COMMAND_TABLES_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_ACTIVE_AGENT_RUNS_ONLY_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_ACTIVE_AGENT_RUNS_ONLY_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_ACTIVE_AGENT_RUNS_ONLY_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_RUN_HISTORY_TABLES_DROPPED_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_RUN_HISTORY_TABLES_DROPPED_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_RUN_HISTORY_TABLES_DROPPED_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_INVITATION_ATTEMPT_STORAGE_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_INVITATION_ATTEMPT_STORAGE_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_INVITATION_ATTEMPT_STORAGE_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_RUN_BUILT_IN_ADMISSIONS_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_RUN_BUILT_IN_ADMISSIONS_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_RUN_BUILT_IN_ADMISSIONS_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CHAT_EVENT_V9_RELEASE_2_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CHAT_EVENT_V9_RELEASE_2_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CHAT_EVENT_V9_RELEASE_2_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_IOS_LIVE_ACTIVITIES_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_IOS_LIVE_ACTIVITIES_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_IOS_LIVE_ACTIVITIES_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CHAT_THREAD_REMOTE_TOGGLES_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CHAT_THREAD_REMOTE_TOGGLES_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CHAT_THREAD_REMOTE_TOGGLES_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CHAT_THREAD_LEGACY_COLUMNS_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CHAT_THREAD_LEGACY_COLUMNS_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CHAT_THREAD_LEGACY_COLUMNS_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CHAT_THREAD_FRAMEWORK_SESSION_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CHAT_THREAD_FRAMEWORK_SESSION_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CHAT_THREAD_FRAMEWORK_SESSION_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_BILLING_LEDGER_AGENT_RUNS_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_BILLING_LEDGER_AGENT_RUNS_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_BILLING_LEDGER_AGENT_RUNS_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CONNECTOR_RESOURCE_SPLIT_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CONNECTOR_RESOURCE_SPLIT_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CONNECTOR_RESOURCE_SPLIT_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_TARGET_VALID:-1}" = "1" ]
        fi
        ;;
      "6060606060606060606060606060606060606060")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_GUEST_STORAGE_COMPLETION_READER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_GUEST_STORAGE_COMPLETION_READER_FLOOR_VALID:-1}" = "1" ]
        fi
        ;;
      "c146c146c146c146c146c146c146c146c146c146")
        [ "${MOCK_PROJECT_WIRE_CONTRACTS_VALID:-1}" = "1" ]
        ;;
      "428f46154beb1a11cdf09f150650c388826e539c")
        [ "${MOCK_PROJECT_RUNNER_READER_VALID:-1}" = "1" ]
        ;;
      "6161616161616161616161616161616161616161")
        [ "${MOCK_STORAGE_DEBUG_CONTRACTS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "2eff576ad75d328676834643c1380ff35c2297e2")
          if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_GUEST_STORAGE_COMPLETION_WRITER_FLOOR_VALID:-1}" = "1" ]
          else
            [ "${MOCK_ANCESTRY_VALID:-1}" = "1" ]
          fi
        ;;
      "c0dec0dec0dec0dec0dec0dec0dec0dec0dec0de")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_RUN_STORAGE_OUTPUT_READER_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_RUN_STORAGE_OUTPUT_READER_FLOOR_VALID:-1}" = "1" ]
        fi
        ;;
      "625c4607ccdcd2d46a5c7227f61419928035e13f")
        [ "${MOCK_PAIR_FREE_DISK_WRITER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "ced5af12a0a881d545d7b6f571fb107365ea9c65")
        [ "${MOCK_CUSTOM_CONNECTOR_SKILL_MIRROR_FREE_API_VALID:-1}" = "1" ]
        ;;
      "e01702c7d762b5d2a76d557db77ccaf19c4f95c8")
        [ "${MOCK_STRUCTURED_DISK_READER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "968063848aea8cf54acd6f56facdf7cdcbd79051")
        [ "${MOCK_FINALIZING_SOURCE_API_WRITER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "430cb92b5431e1554d0a1dceed6d9cfb27762921")
        [ "${MOCK_RUNNER_STATE_WSS_INGRESS_FREE_FLOOR_VALID:-1}" = "1" ]
        ;;
      "190cdfba6440b50469117758156616447d707b81")
        [ "${MOCK_STRIPE_INVOICE_PAID_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "26bacab4693d32e4a4453dce5c84e565d7129b9c")
        [ "${MOCK_RUN_OUTPUT_MEMORY_CITATION_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "94389e2203aaa62408b780156c2cf8f9a9cc5414")
        [ "${MOCK_MEMBER_PREFERENCE_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "222d8618346194b5af227c5e147a0076181ee3e0")
        [ "${MOCK_PROACTIVE_ACTION_PREFERENCE_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "11b6837e854dcd643e31ca309b450b7a15a5de37")
        [ "${MOCK_ARTIFACT_AUTO_OPEN_PREFERENCE_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "c8de6212dc54a5aae0d4658acf1afa6a35f939ab")
        if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_DAV_RUNNER_READER_VALID:-1}" = "1" ]
        else
          [ "${MOCK_DAV_API_READER_VALID:-1}" = "1" ]
        fi
        ;;
      "b610ff61043274157618e3925b13a66dc56ef84b")
        [ "${MOCK_FINALIZING_SOURCE_RUNNER_READER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d")
        [ "${MOCK_OPENAI_IMAGE_ACCOUNTING_VALID:-1}" = "1" ]
        ;;
      "5959595959595959595959595959595959595959")
        [ "${MOCK_WECHAT_WORKFLOWS_ONLY_FLOOR_VALID:-1}" = "1" ]
        ;;
      "dfff1605013103371cd90962ee5b54c80fc93140")
        [ "${MOCK_BUNDLED_CLI_RUNNER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "dd2aafc0a6287cf153965e2fda3db78d192781a4")
        [ "${MOCK_REMOTE_DIRECTORY_READER_VALID:-1}" = "1" ]
        ;;
      "dcb3ce10bce5c4d9e8f7c27586b5ccb876fcf290")
          if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_DIRECT_DISPATCH_GZIP_READER_VALID:-1}" = "1" ]
          else
            [ "${MOCK_ANCESTRY_VALID:-1}" = "1" ]
          fi
        ;;
      "$MOCK_MODEL_PROVIDER_PLACEHOLDER_READER_FLOOR")
          if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_MODEL_PROVIDER_PLACEHOLDER_RUNNER_VALID:-1}" = "1" ]
          else
            [ "${MOCK_ANCESTRY_VALID:-1}" = "1" ]
          fi
        ;;
      "37e6bb51029f05ff1d7a7a6c28b03f139dfd067c")
        [ "${MOCK_LINK_GRANT_WRITER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "52525252525252525252525252525252525252ab")
        [ "${MOCK_WORKFLOW_NAME_SCOPES_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4747474747474747474747474747474747474747")
        [ "${MOCK_NATIVE_BRIEF_MEMBER_RUNTIME_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4646464646464646464646464646464646464646")
        [ "${MOCK_DESKTOP_MIGRATION_HOP_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4545454545454545454545454545454545454545")
        [ "${MOCK_COMPUTER_USE_HOST_SESSION_ONLY_FLOOR_VALID:-1}" = "1" ]
        ;;
      "9fa8da0d3d25e75e0dcfdd3292e1e2bbe6fe262f")
        [ "${MOCK_CHAT_THREAD_PROVENANCE_FLOOR_VALID:-1}" = "1" ]
        ;;
      "febec8a3399be74b0f14a89cb9f42e39dd5ce69f")
        [ "${MOCK_BLANK_RUNNER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "0367d976a87fe1251fcb9b6cfe545a8b24e4f2b6")
        [ "${MOCK_BALANCE_RUNNER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4558c9fac46ce1a96a25745b477b32b70dab7ae6")
        [ "${MOCK_CHAT_THREAD_DRAFT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "7a187fa0a3fe2f23a134c7cdff66ee9c7e2bdb38")
        [ "${MOCK_CHAT_THREAD_DRAFT_OWNER_KEY_FLOOR_VALID:-1}" = "1" ]
        ;;
      "cdeec36c168636b1a2e510e660eb6139c9c4e07a")
        [ "${MOCK_COMPUTER_USE_AUDIT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "98b5515ae2874128734b19a17b96dc8c6c7afe47")
        [ "${MOCK_CHAT_SEARCH_GIN_FLOOR_VALID:-1}" = "1" ]
        ;;
      "ee863a302a6c547f94e50ec4069f70910d68bee2")
        [ "${MOCK_ADVISORY_LOCK_PREPARATION_FLOOR_VALID:-1}" = "1" ]
        ;;
      "84ac71914345b8360f3df43cc2cd47f0a8af7a23")
        [ "${MOCK_QUEUED_RUN_PROMOTION_FLOOR_VALID:-1}" = "1" ]
        ;;
      "553fc566b7e9be2cd4a8c1de314d55939b99490a")
        [ "${MOCK_UNIFIED_CHAT_QUEUE_FLOOR_VALID:-1}" = "1" ]
        ;;
      "fd5104417a0cf41116ce9cb9c1aeb2fa3b5e14da")
        [ "${MOCK_RUNNER_STEER_ENDPOINTS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "45b537a596a153a91b76c3bc7223187840f52775")
        [ "${MOCK_VIDEO_GENERATION_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "$MOCK_LATER_FEEDBACK_FLOOR")
        [ "${MOCK_LATER_FEEDBACK_TARGET_VALID:-1}" = "1" ]
        ;;
      "$MOCK_WIDGET_PUSH_COLUMNS_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_WIDGET_PUSH_COLUMNS_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_WIDGET_PUSH_COLUMNS_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_AGENT_CONNECTOR_SCHEMA_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_AGENT_CONNECTOR_SCHEMA_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_AGENT_CONNECTOR_SCHEMA_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_AGENT_API_PROFILE_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_AGENT_API_PROFILE_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_AGENT_API_PROFILE_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CONNECTOR_SKILL_VIEW_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CONNECTOR_SKILL_VIEW_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CONNECTOR_SKILL_VIEW_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_MEMBER_CONNECTOR_POLICY_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_MEMBER_CONNECTOR_POLICY_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_MEMBER_CONNECTOR_POLICY_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_OPTIONAL_STORAGE_MOUNT_PATH_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_OPTIONAL_STORAGE_MOUNT_PATH_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_OPTIONAL_STORAGE_MOUNT_PATH_VALID:-1}" = "1" ]
        fi
        ;;
      "${MOCK_FEISHU_ACTIVE_INSTALLATION_API_COMMIT-$MOCK_FEISHU_ACTIVE_INSTALLATION_API_FLOOR}")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_FEISHU_ACTIVE_INSTALLATION_API_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_FEISHU_ACTIVE_INSTALLATION_API_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_ARTIFACT_URL_SCANNER_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_ARTIFACT_URL_SCANNER_ON_MAIN:-1}" = "1" ] ;;
          "$TARGET_COMMIT") [ "${MOCK_ARTIFACT_URL_SCANNER_TARGET_VALID:-1}" = "1" ] ;;
          *) exit 1 ;;
        esac
        ;;
      "$MOCK_CAMPAIGN_TABLES_DROPPED_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_CAMPAIGN_TABLES_DROPPED_ON_MAIN:-1}" = "1" ] ;;
          "$TARGET_COMMIT") [ "${MOCK_CAMPAIGN_TABLES_DROPPED_TARGET_VALID:-1}" = "1" ] ;;
          *) exit 1 ;;
        esac
        ;;
      "$MOCK_PHONE_USE_INDEPENDENT_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_PHONE_USE_INDEPENDENT_ON_MAIN:-1}" = "1" ] ;;
          "$TARGET_COMMIT") [ "${MOCK_PHONE_USE_INDEPENDENT_TARGET_VALID:-1}" = "1" ] ;;
          *) exit 1 ;;
        esac
        ;;
      "$MOCK_SHARED_SUBSCRIPTION_USAGE_FLOOR")
        case "${4:-}" in
          origin/main) [ "${MOCK_SHARED_SUBSCRIPTION_USAGE_ON_MAIN:-1}" = "1" ] ;;
          "$TARGET_COMMIT") [ "${MOCK_SHARED_SUBSCRIPTION_USAGE_TARGET_VALID:-1}" = "1" ] ;;
          *) exit 1 ;;
        esac
        ;;
      "$MOCK_MEMBER_MEMORY_PROTOCOL_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_MEMBER_MEMORY_PROTOCOL_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_MEMBER_MEMORY_PROTOCOL_VALID:-1}" = "1" ]
        fi
        ;;
      "66e1cae65d0468a50149f0dafab9d0d35abd0819")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_RUN_REFERENCE_PREPARATION_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_RUN_REFERENCE_PREPARATION_VALID:-1}" = "1" ]
        fi
        ;;
      "6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a")
        [ "${MOCK_PI_MEMORY_RETIRED_FLOOR_VALID:-1}" = "1" ]
        ;;
      "a635ec3afa20cdb5df9c8125afe6cec24ef53e16")
        [ "${MOCK_PI_OPENROUTER_VERSIONED_WRITER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "b6919718b6d856dfa3a7c500b6e899dd3fde7674")
        [ "${MOCK_MODEL_EXECUTION_CAPTURE_WRITER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "3d93ff8d4b4a07a5888e3030e69b340f40da0ad4")
        [ "${MOCK_CHAT_THREAD_SNAPSHOT_R2_ONLY_FLOOR_VALID:-1}" = "1" ]
        ;;
      "2222222222222222222222222222222222222222")
        [ "${MOCK_PUBLIC_BRAND_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "3333333333333333333333333333333333333333")
        [ "${MOCK_AGENT_RUN_HEARTBEAT_DROP_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4444444444444444444444444444444444444444")
        [ "${MOCK_PERSONAL_SUBSCRIPTION_FLOOR_VALID:-1}" = "1" ]
        ;;
      "5555555555555555555555555555555555555555")
        [ "${MOCK_SNAPSHOT_JSONB_DROP_FLOOR_VALID:-1}" = "1" ]
        ;;
      "6666666666666666666666666666666666666666")
        [ "${MOCK_STRIPE_PORTAL_FLOOR_VALID:-1}" = "1" ]
        ;;
      "ab56ab56ab56ab56ab56ab56ab56ab56ab56ab56")
        [ "${MOCK_STRIPE_REWARDS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "7777777777777777777777777777777777777777")
        [ "${MOCK_CHAT_EVENT_SCHEMA_HEADER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "8888888888888888888888888888888888888888")
        [ "${MOCK_RETIRED_PREFERENCE_COLUMNS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1")
        [ "${MOCK_CHAT_EVENT_V8_FLOOR_VALID:-1}" = "1" ]
        ;;
      "b4a90a6b3f79527f91836df6a2bcc8fe81c622e8")
        [ "${MOCK_AGENT_INSTRUCTIONS_API_FLOOR_VALID:-1}" = "1" ]
        ;;
      "da0dc9cd1b21ecdd91200fb1cad8600ee5fdfd29")
        [ "${MOCK_AGENT_INSTRUCTIONS_RUNNER_FLOOR_VALID:-1}" = "1" ]
        ;;
      "7272727272727272727272727272727272727272")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CONTENT_BUNDLE_ARCHIVE_READER_ON_MAIN:-1}" = "1" ]
        elif [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_CONTENT_BUNDLE_ARCHIVE_RUNNER_VALID:-1}" = "1" ]
        else
          [ "${MOCK_CONTENT_BUNDLE_ARCHIVE_API_VALID:-1}" = "1" ]
        fi
        ;;
      "$MOCK_CONTENT_BUNDLE_REFERENCE_API_FLOOR")
        if [ "${4:-}" = "origin/main" ]; then
          [ "${MOCK_CONTENT_BUNDLE_REFERENCE_API_ON_MAIN:-1}" = "1" ]
        else
          [ "${MOCK_CONTENT_BUNDLE_REFERENCE_API_VALID:-1}" = "1" ]
        fi
        ;;
      "fc8f99468cc7946843620ff655ae22c09f9cb2ae")
        if [ "${4:-}" = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]; then
          [ "${MOCK_CONTENT_BUNDLE_RUNNER_VALID:-1}" = "1" ]
        else
          [ "${MOCK_CONTENT_BUNDLE_API_VALID:-1}" = "1" ]
        fi
        ;;
      "1414141414141414141414141414141414141414")
        [ "${MOCK_BROWSER_SESSION_MUTATIONS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7")
        [ "${MOCK_RUN_WEBHOOK_PATHS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "5858585858585858585858585858585858585858")
        [ "${MOCK_HOSTED_SITE_URL_ROUTING_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4343434343434343434343434343434343434343")
        [ "${MOCK_COMPUTER_USE_COMMAND_NOTIFICATIONS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1212121212121212121212121212121212121212")
        [ "${MOCK_RETIRED_INTEGRATION_AGENT_TABLES_FLOOR_VALID:-1}" = "1" ]
        ;;
      "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")
        [ "${MOCK_VIDEO_MODEL_COLUMNS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1313131313131313131313131313131313131313")
        [ "${MOCK_IMAGE_MODEL_THREAD_COLUMNS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1515151515151515151515151515151515151515")
        [ "${MOCK_VIDEO_ENTITLEMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1616161616161616161616161616161616161616")
        [ "${MOCK_RETIRED_MODEL_CONFIGURATION_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1717171717171717171717171717171717171717")
        [ "${MOCK_CHAT_THREAD_PROVIDER_PIN_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1818181818181818181818181818181818181818")
        [ "${MOCK_DEAD_MODEL_PROVIDER_COLUMNS_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1919191919191919191919191919191919191919")
        [ "${MOCK_CONNECTOR_CATALOG_RELEASE_2_FLOOR_VALID:-1}" = "1" ]
        ;;
      "3737373737373737373737373737373737373737")
        [ "${MOCK_MODEL_ROUTE_STATE_FLOOR_VALID:-1}" = "1" ]
        ;;
      "3838383838383838383838383838383838383838")
        [ "${MOCK_PI_STABLE_CONTEXT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "3939393939393939393939393939393939393939")
        [ "${MOCK_PI_DEBUG_TRACE_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4040404040404040404040404040404040404040")
        [ "${MOCK_CONNECTOR_CATALOG_PAYLOAD_INDEPENDENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4141414141414141414141414141414141414141")
        [ "${MOCK_USAGE_ALLOWANCE_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4848484848484848484848484848484848484848")
        [ "${MOCK_SSH_CANONICAL_TRANSPORT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "4949494949494949494949494949494949494949")
        [ "${MOCK_OFFICIAL_RESULT_EMAIL_RUNTIME_FLOOR_VALID:-1}" = "1" ]
        ;;
      "5050505050505050505050505050505050505050")
        [ "${MOCK_OFFICIAL_RESULT_EMAIL_STORAGE_CONTRACTION_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1638163816381638163816381638163816381638")
        [ "${MOCK_OFFICIAL_STORAGE_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1658165816581658165816581658165816581658")
        [ "${MOCK_ARTIFACT_STORAGE_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1660166016601660166016601660166016601660")
        [ "${MOCK_WORKFLOW_BACKFILL_RUNTIME_RETIREMENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1677167716771677167716771677167716771677")
        [ "${MOCK_CLAIMED_WORKFLOW_ATTACHMENT_REMOVAL_FLOOR_VALID:-1}" = "1" ]
        ;;
      "1688168816881688168816881688168816881688")
        [ "${MOCK_MEMORY_VERSION_RETIREMENT_FENCE_FLOOR_VALID:-1}" = "1" ]
        ;;
      "5151515151515151515151515151515151515151")
        [ "${MOCK_SSH_NEEDS_REBIND_INDEPENDENT_FLOOR_VALID:-1}" = "1" ]
        ;;
      "5757575757575757575757575757575757575757")
        [ "${MOCK_VNC_CANONICAL_METADATA_FLOOR_VALID:-1}" = "1" ]
        ;;
      "5656565656565656565656565656565656565656")
        [ "${MOCK_SESSION_CONVERSATION_RUNTIME_FLOOR_VALID:-1}" = "1" ]
        ;;
      "5252525252525252525252525252525252525252")
        [ "${MOCK_SESSION_STORAGE_MOUNT_RUNTIME_FLOOR_VALID:-1}" = "1" ]
        ;;
      *)
        [ "${MOCK_ANCESTRY_VALID:-1}" = "1" ]
        ;;
    esac
    ;;
  log)
    case "$*" in
      *1806_retire_chat_instant.sql*)
        printf '%s\n' '1806180618061806180618061806180618061806'
        ;;
      *1634_connector_identity_writer_preparation.sql*)
        [ "${MOCK_CONNECTOR_IDENTITY_PREPARATION_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CONNECTOR_IDENTITY_PREPARATION_COMMIT-c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3}"
        ;;
      *rollback-floors/single-character-skill-capability-free-api*)
        printf '%s\n' "${MOCK_SINGLE_CHARACTER_SKILL_CAPABILITY_FREE_API_COMMIT-deadc0dedeadc0dedeadc0dedeadc0dedeadc0de}"
        ;;
      *rollback-floors/single-character-skill-bundle-reader*)
        printf '%s\n' "${MOCK_SINGLE_CHARACTER_SKILL_API_COMMIT-f00df00df00df00df00df00df00df00df00df00d}"
        ;;
      *rollback-floors/connector-skill-bundle-claims*)
        printf '%s\n' "${MOCK_CONNECTOR_SKILL_BUNDLE_CLAIMS_COMMIT-7474747474747474747474747474747474747474}"
        ;;
      *rollback-floors/runner-direct-debug-axiom*)
        printf '%s\n' "${MOCK_RUNNER_DIRECT_DEBUG_AXIOM_COMMIT-c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8c8}"
        ;;
      *rollback-floors/teams-upload-v2-cli*)
        printf '%s\n' "${MOCK_TEAMS_UPLOAD_V2_CLI_COMMIT-6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e6e}"
        ;;
      *rollback-floors/teams-identity-retirement-preparation*)
        printf '%s\n' "${MOCK_TEAMS_IDENTITY_PREPARATION_COMMIT-7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d7d}"
        ;;
      *rollback-floors/seed-skill-bundle-only-api*)
        printf '%s\n' "${MOCK_SEED_SKILL_BUNDLE_ONLY_API_COMMIT-7373737373737373737373737373737373737373}"
        ;;
      *rollback-floors/vercel-oauth-v2-api*)
        printf '%s\n' "${MOCK_VERCEL_OAUTH_V2_API_COMMIT-7676767676767676767676767676767676767676}"
        ;;
      *1538_retire_workflow_publication_bridge.sql*)
        printf '%s\n' "${MOCK_WORKFLOW_PUBLICATION_BRIDGE_COMMIT-c11cc11cc11cc11cc11cc11cc11cc11cc11cc11c}"
        ;;
      *rollback-floors/task-link-grants-independent-api*)
        printf '%s\n' "${MOCK_TASK_LINK_GRANTS_COMMIT-ab91ab91ab91ab91ab91ab91ab91ab91ab91ab91}"
        ;;
      *packages/core/src/official-workflow-artifact.ts*)
        printf '%s\n' "${MOCK_OFFICIAL_WORKFLOW_ARTIFACT_READER_COMMIT-bcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbcbc}"
        ;;
      *rollback-floors/sandbox-network-api*)
        printf '%s\n' "${MOCK_SANDBOX_NETWORK_API_COMMIT-3cab3cab3cab3cab3cab3cab3cab3cab3cab3cab}"
        ;;
      *rollback-floors/thread-nodes-ga-api*)
        printf '%s\n' "${MOCK_THREAD_NODES_GA_COMMIT-abcdeabcdeabcdeabcdeabcdeabcdeabcdeabcde}"
        ;;
      *rollback-floors/remote-audit-host-kinds-api*)
        printf '%s\n' "${MOCK_REMOTE_AUDIT_API_COMMIT-a0d1a0d1a0d1a0d1a0d1a0d1a0d1a0d1a0d1a0d1}"
        ;;
      *rollback-floors/workflow-task-fact-reader-api*)
        printf '%s\n' "${MOCK_WORKFLOW_TASK_FACT_READER_COMMIT-facefeedfacefeedfacefeedfacefeedfacefeed}"
        ;;
      *rollback-floors/content-bundle-archive-reader*)
        printf '%s\n' "${MOCK_CONTENT_BUNDLE_ARCHIVE_READER_COMMIT-7272727272727272727272727272727272727272}"
        ;;
      *rollback-floors/workflow-attachments-direct*)
        printf '%s\n' "${MOCK_WORKFLOW_ATTACHMENT_COMMIT-7171717171717171717171717171717171717171}"
        ;;
      *rollback-floors/openai-image-mainline-accounting-api*)
        printf '%s\n' "${MOCK_OPENAI_IMAGE_ACCOUNTING_COMMIT-8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d8d}"
        ;;
      *rollback-floors/wechat-workflows-only*)
        printf '%s\n' "${MOCK_WECHAT_WORKFLOWS_ONLY_COMMIT-5959595959595959595959595959595959595959}"
        ;;
      *1616_retire_agents_table.sql*)
        printf '%s\n' "bcd1540000000000000000000000000000000000"
        ;;
      *1731_drop_agent_run_callbacks.sql*)
        printf '%s\n' "${MOCK_AGENT_RUN_CALLBACKS_CONTRACTION_COMMIT-e7a1b2c3d4e5f60718293a4b5c6d7e8f9a0b1c2d}"
        ;;
      *1375_workflow_name_scopes.sql*)
        printf '%s\n' '52525252525252525252525252525252525252ab'
        ;;
      *desktop-electron-migration-release.ts*)
        printf '%s\n' '4646464646464646464646464646464646464646'
        ;;
      *src/runtime/computer-use-host.ts*)
        printf '%s\n' "${MOCK_COMPUTER_USE_HOST_SESSION_ONLY_COMMIT-4545454545454545454545454545454545454545}"
        ;;
      *src/runtime/org-members-metadata.ts*)
        printf '%s\n' "${MOCK_NATIVE_BRIEF_MEMBER_RUNTIME_COMMIT-4747474747474747474747474747474747474747}"
        ;;
      *1255_retire_public_brand.sql*)
        printf '%s\n' '2222222222222222222222222222222222222222'
        ;;
      *1259_drop_agent_runs_last_heartbeat_at.sql*)
        printf '%s\n' '3333333333333333333333333333333333333333'
        ;;
      *1260_personal_subscription_account_only.sql*)
        printf '%s\n' '4444444444444444444444444444444444444444'
        ;;
      *1261_drop_chat_thread_snapshot_jsonb.sql*)
        printf '%s\n' '5555555555555555555555555555555555555555'
        ;;
      *stripe-portal-purpose-only*)
        printf '%s\n' "${MOCK_STRIPE_PORTAL_COMMIT-6666666666666666666666666666666666666666}"
        ;;
      *stripe-only-external-rewards*)
        printf '%s\n' "${MOCK_STRIPE_REWARDS_COMMIT-ab56ab56ab56ab56ab56ab56ab56ab56ab56ab56}"
        ;;
      *chat-event-schema-header-retired*)
        printf '%s\n' '7777777777777777777777777777777777777777'
        ;;
      *1274_drop_retired_voice_reasoning_collection_columns.sql*)
        printf '%s\n' '8888888888888888888888888888888888888888'
        ;;
      *1283_drop_retired_video_model_columns.sql*)
        printf '%s\n' 'eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee'
        ;;
      *1287_drop_image_model_thread_columns.sql*)
        printf '%s\n' '1313131313131313131313131313131313131313'
        ;;
      *1315_drop_retired_video_entitlement.sql*)
        printf '%s\n' "${MOCK_VIDEO_ENTITLEMENT_COMMIT-1515151515151515151515151515151515151515}"
        ;;
      *1330_drop_retired_model_configuration_columns.sql*)
        printf '%s\n' '1616161616161616161616161616161616161616'
        ;;
      *1332_drop_chat_thread_provider_pin_columns.sql*)
        printf '%s\n' '1717171717171717171717171717171717171717'
        ;;
      *1333_drop_dead_model_provider_columns.sql*)
        printf '%s\n' '1818181818181818181818181818181818181818'
        ;;
      *1334_connector_catalog_release_2_contraction.sql*)
        printf '%s\n' '1919191919191919191919191919191919191919'
        ;;
      *1338_retire_model_route_state.sql*)
        printf '%s\n' '3737373737373737373737373737373737373737'
        ;;
      *1343_retire_pi_stable_context.sql*)
        printf '%s\n' '3838383838383838383838383838383838383838'
        ;;
      *1345_outstanding_the_hood.sql*)
        printf '%s\n' '3939393939393939393939393939393939393939'
        ;;
      *1348_connector_catalog_payload_independent_api.sql*)
        printf '%s\n' "${MOCK_CONNECTOR_CATALOG_PAYLOAD_INDEPENDENT_COMMIT-4040404040404040404040404040404040404040}"
        ;;
      *1356_drop_organization_usage_allowance.sql*)
        printf '%s\n' '4141414141414141414141414141414141414141'
        ;;
      *1365_tailscale_private_ssh.sql*)
        printf '%s\n' "${MOCK_SSH_CANONICAL_TRANSPORT_COMMIT-4848484848484848484848484848484848484848}"
        ;;
      *1382_retire_official_result_email_runtime.sql*)
        printf '%s\n' '4949494949494949494949494949494949494949'
        ;;
      *1653_archive_proactive_workflow_history.sql*)
        echo a149a149a149a149a149a149a149a149a149a149
        ;;
      *1638_retire_official_workflow_installation_state.sql*)
        printf '%s\n' '1638163816381638163816381638163816381638'
        ;;
      *1658_drop_retired_artifact_tables_and_rename_shares.sql*)
        printf '%s\n' "${MOCK_ARTIFACT_STORAGE_RETIREMENT_COMMIT-1658165816581658165816581658165816581658}"
        ;;
      *1660_retire_legacy_workflow_attachment_ownership.sql*)
        printf '%s\n' "${MOCK_WORKFLOW_BACKFILL_RUNTIME_RETIREMENT_COMMIT-1660166016601660166016601660166016601660}"
        ;;
      *1677_drop_claimed_workflow_attachment_run_fk.sql*)
        printf '%s\n' "${MOCK_CLAIMED_WORKFLOW_ATTACHMENT_REMOVAL_COMMIT-1677167716771677167716771677167716771677}"
        ;;
      *1688_add_memory_version_retiring_at.sql*)
        printf '%s\n' "${MOCK_MEMORY_VERSION_RETIREMENT_FENCE_COMMIT-1688168816881688168816881688168816881688}"
        ;;
      *1386_drop_official_result_email_storage.sql*)
        printf '%s\n' '5050505050505050505050505050505050505050'
        ;;
      *.github/rollback-floors/project-wire-contracts*)
        printf '%s\n' "${MOCK_PROJECT_WIRE_CONTRACTS_COMMIT-c146c146c146c146c146c146c146c146c146c146}"
        ;;
      *.github/rollback-floors/storage-debug-contracts*)
        printf '%s\n' "${MOCK_STORAGE_DEBUG_CONTRACTS_COMMIT-6161616161616161616161616161616161616161}"
        ;;
      *.github/rollback-floors/vnc-native-networks-canonical-metadata*)
        printf '%s\n' "${MOCK_VNC_CANONICAL_METADATA_COMMIT-5757575757575757575757575757575757575757}"
        ;;
      *.github/rollback-floors/session-conversation-runtime*)
        printf '%s\n' "${MOCK_SESSION_CONVERSATION_RUNTIME_COMMIT-5656565656565656565656565656565656565656}"
        ;;
      *runtime/agent-session.ts*)
        printf '%s\n' "${MOCK_SESSION_STORAGE_MOUNT_RUNTIME_COMMIT-5252525252525252525252525252525252525252}"
        ;;
      *src/runtime/ssh-connection.ts*)
        printf '%s\n' "${MOCK_SSH_NEEDS_REBIND_INDEPENDENT_COMMIT-5151515151515151515151515151515151515151}"
        ;;
      *chat-event-v8*)
        printf '%s\n' "${MOCK_CHAT_EVENT_V8_COMMIT-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa1}"
        ;;
      *pi-memory-retired*)
        printf '%s\n' "${MOCK_PI_MEMORY_RETIRED_COMMIT-6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a}"
        ;;
      *browser-session-mutations*)
        printf '%s\n' "${MOCK_BROWSER_SESSION_MUTATIONS_COMMIT-1414141414141414141414141414141414141414}"
        ;;
      *run-mitm-webhooks*)
        printf '%s\n' "${MOCK_RUN_WEBHOOK_PATHS_COMMIT-a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7}"
        ;;
      *hosted-site-url-routing*)
        printf '%s\n' '5858585858585858585858585858585858585858'
        ;;
      *computer-use-command-notifications*)
        printf '%s\n' "${MOCK_COMPUTER_USE_COMMAND_NOTIFICATIONS_COMMIT-4343434343434343434343434343434343434343}"
        ;;
      *1282_drop_retired_integration_agent_tables.sql*)
        printf '%s\n' '1212121212121212121212121212121212121212'
        ;;
      *)
        exit 2
        ;;
    esac
    ;;
  tag)
    printf 'vm0-v1.2.3\n'
    ;;
  show)
    case "${2:-}" in
      "origin/main:.github/rollback-floors/model-provider-placeholder-reader")
        printf '%s\n' "$MOCK_MODEL_PROVIDER_PLACEHOLDER_READER_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/single-character-skill-bundle-reader")
        [ "${MOCK_SINGLE_CHARACTER_SKILL_READ_FAIL:-0}" = "0" ] || exit 1
        printf '%s\n' "${MOCK_SINGLE_CHARACTER_SKILL_RUNNER_COMMIT-beefbeefbeefbeefbeefbeefbeefbeefbeefbeef}"
        ;;
      "origin/main:.github/rollback-floors/template-guidance-bundle-writer")
        [ "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_COMMIT-$MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/startup-inputs")
        printf '%s\n' "$MOCK_STARTUP_INPUTS_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/template-guidance-bundle-reader")
        [ "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_COMMIT-$MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/registry-archive-reader")
        [ "${MOCK_REGISTRY_ARCHIVE_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_REGISTRY_ARCHIVE_READER_COMMIT-$MOCK_REGISTRY_ARCHIVE_READER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/built-in-skill-catalog-api")
        [ "${MOCK_BUILT_IN_SKILL_CATALOG_API_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_BUILT_IN_SKILL_CATALOG_API_COMMIT-$MOCK_BUILT_IN_SKILL_CATALOG_API_FLOOR}"
        ;;
      *rollback-floors/content-bundle-reference-only-api*)
        [ "${MOCK_CONTENT_BUNDLE_REFERENCE_API_AVAILABLE:-1}" = "1" ] || exit 1
        printf '%s\n' "${MOCK_CONTENT_BUNDLE_REFERENCE_API_COMMIT-$MOCK_CONTENT_BUNDLE_REFERENCE_API_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/suggestion-later-feedback")
        [ "${MOCK_LATER_FEEDBACK_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_LATER_FEEDBACK_COMMIT-$MOCK_LATER_FEEDBACK_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/ios-widget-push-columns-independent-api")
        [ "${MOCK_WIDGET_PUSH_COLUMNS_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_WIDGET_PUSH_COLUMNS_COMMIT-$MOCK_WIDGET_PUSH_COLUMNS_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/agent-connector-schema-independent-api")
        [ "${MOCK_AGENT_CONNECTOR_SCHEMA_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_AGENT_CONNECTOR_SCHEMA_COMMIT-$MOCK_AGENT_CONNECTOR_SCHEMA_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/agent-api-profile-independent-api")
        [ "${MOCK_AGENT_API_PROFILE_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_AGENT_API_PROFILE_COMMIT-$MOCK_AGENT_API_PROFILE_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/custom-connector-skill-publication-view-independent-api")
        [ "${MOCK_CONNECTOR_SKILL_VIEW_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CONNECTOR_SKILL_VIEW_COMMIT-$MOCK_CONNECTOR_SKILL_VIEW_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/member-connector-account-policy")
        [ "${MOCK_MEMBER_CONNECTOR_POLICY_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_MEMBER_CONNECTOR_POLICY_COMMIT-$MOCK_MEMBER_CONNECTOR_POLICY_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/optional-storage-mount-path-completion-reader")
        [ "${MOCK_OPTIONAL_STORAGE_MOUNT_PATH_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_OPTIONAL_STORAGE_MOUNT_PATH_COMMIT-$MOCK_OPTIONAL_STORAGE_MOUNT_PATH_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/feishu-active-installation-api")
        [ "${MOCK_FEISHU_ACTIVE_INSTALLATION_API_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_FEISHU_ACTIVE_INSTALLATION_API_COMMIT-$MOCK_FEISHU_ACTIVE_INSTALLATION_API_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/artifact-url-scanner-api")
        [ "${MOCK_ARTIFACT_URL_SCANNER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_ARTIFACT_URL_SCANNER_COMMIT-$MOCK_ARTIFACT_URL_SCANNER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/campaign-tables-dropped-api")
        [ "${MOCK_CAMPAIGN_TABLES_DROPPED_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CAMPAIGN_TABLES_DROPPED_COMMIT-$MOCK_CAMPAIGN_TABLES_DROPPED_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/phone-use-independent-api")
        [ "${MOCK_PHONE_USE_INDEPENDENT_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_PHONE_USE_INDEPENDENT_COMMIT-$MOCK_PHONE_USE_INDEPENDENT_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/shared-subscription-usage-api")
        [ "${MOCK_SHARED_SUBSCRIPTION_USAGE_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_SHARED_SUBSCRIPTION_USAGE_COMMIT-$MOCK_SHARED_SUBSCRIPTION_USAGE_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/member-memory-dual-writer")
        [ "${MOCK_MEMBER_MEMORY_PROTOCOL_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_MEMBER_MEMORY_PROTOCOL_COMMIT-$MOCK_MEMBER_MEMORY_PROTOCOL_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/run-reference-preparation")
        [ "${MOCK_RUN_REFERENCE_PREPARATION_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_RUN_REFERENCE_PREPARATION_COMMIT-66e1cae65d0468a50149f0dafab9d0d35abd0819}"
        ;;
      "origin/main:.github/rollback-floors/official-workflow-bundle-reader")
        [ "${MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_COMMIT-$MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/home-cache-capacity-reader")
        [ "${MOCK_HOME_CACHE_CAPACITY_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_HOME_CACHE_CAPACITY_READER_COMMIT-$MOCK_HOME_CACHE_CAPACITY_READER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/home-cache-slim-metadata-reader")
        [ "${MOCK_HOME_CACHE_SLIM_METADATA_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_HOME_CACHE_SLIM_METADATA_READER_COMMIT-$MOCK_HOME_CACHE_SLIM_METADATA_READER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/run-events-columns-independent-api")
        printf '%s\n' "$MOCK_RUN_EVENTS_COLUMNS_INDEPENDENT_API"
        ;;
      "origin/main:.github/rollback-floors/runner-firewall-catalog-get")
        printf '%s\n' "$MOCK_RUNNER_FIREWALL_CATALOG_GET_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/retired-remote-storage")
        [ "${MOCK_RETIRED_REMOTE_STORAGE_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_RETIRED_REMOTE_STORAGE_COMMIT-$MOCK_RETIRED_REMOTE_STORAGE_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/legacy-remote-auth-retired-api")
        [ "${MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_COMMIT-$MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/runner-browser-rpc")
        [ "${MOCK_RUNNER_BROWSER_RPC_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_RUNNER_BROWSER_RPC_COMMIT-$MOCK_RUNNER_BROWSER_RPC_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/antigravity-guest-auth-synthesis")
        printf '%s\n' "$MOCK_ANTIGRAVITY_GUEST_AUTH_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/run-events-release-1")
        printf '%s\n' "$MOCK_RUN_EVENTS_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/sandbox-lease-independent-api")
        printf '%s\n' "$MOCK_SANDBOX_LEASE_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/api-task-retirement")
        [ "${MOCK_API_TASK_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "$MOCK_API_TASK_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/remote-directory-kinds-api")
        [ "${MOCK_REMOTE_DIRECTORY_API_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "$MOCK_REMOTE_DIRECTORY_API_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/thread-nodes-runner")
        printf '%s\n' "$MOCK_THREAD_NODES_RUNNER_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/node-v3-callers-runner")
        printf '%s\n' "$MOCK_NODE_V3_CALLERS"
        ;;
      "origin/main:.github/rollback-floors/node-v3-hosts")
        printf '%s\n' "$MOCK_NODE_V3_HOSTS_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/node-tunnel-v2")
        printf '%s\n' "$MOCK_NODE_TUNNEL_V2_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/data-router-response-id")
        [ "${MOCK_DATA_ROUTER_RESPONSE_ID_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_DATA_ROUTER_RESPONSE_ID_COMMIT-$MOCK_DATA_ROUTER_RESPONSE_ID_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/data-router-stateless-mcp-api")
        [ "${MOCK_DATA_ROUTER_STATELESS_MCP_API_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_DATA_ROUTER_STATELESS_MCP_API_COMMIT-$MOCK_DATA_ROUTER_STATELESS_MCP_API_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/desktop-manifest-r2-reader")
        [ "${MOCK_DESKTOP_MANIFEST_R2_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "$MOCK_DESKTOP_MANIFEST_R2_READER_FLOOR"
        ;;
      "origin/main:.github/rollback-floors/decoded-storage-capacity-reader")
        [ "${MOCK_DECODED_STORAGE_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_DECODED_STORAGE_READER_COMMIT-$MOCK_DECODED_STORAGE_READER_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/connector-diagnostic-targets")
        [ "${MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_COMMIT-$MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/retired-billing-issuance")
        [ "${MOCK_RETIRED_BILLING_ISSUANCE_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_RETIRED_BILLING_ISSUANCE_COMMIT-$MOCK_RETIRED_BILLING_ISSUANCE_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/pi-codex-writer-retired")
        [ "${MOCK_PI_CODEX_WRITER_RETIRED_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_PI_CODEX_WRITER_RETIRED_COMMIT-$MOCK_PI_CODEX_WRITER_RETIRED_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/pi-route-class-reader-retired")
        [ "${MOCK_PI_ROUTE_CLASS_READER_RETIRED_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_PI_ROUTE_CLASS_READER_RETIRED_COMMIT-$MOCK_PI_ROUTE_CLASS_READER_RETIRED_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/antigravity-member-profiles-independent-api")
        [ "${MOCK_ANTIGRAVITY_MEMBER_PROFILES_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_ANTIGRAVITY_MEMBER_PROFILES_COMMIT-$MOCK_ANTIGRAVITY_MEMBER_PROFILES_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/remote-shell-command-tables-independent-api")
        [ "${MOCK_REMOTE_SHELL_COMMAND_TABLES_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_REMOTE_SHELL_COMMAND_TABLES_COMMIT-$MOCK_REMOTE_SHELL_COMMAND_TABLES_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/active-agent-runs-only-api")
        [ "${MOCK_ACTIVE_AGENT_RUNS_ONLY_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_ACTIVE_AGENT_RUNS_ONLY_COMMIT-$MOCK_ACTIVE_AGENT_RUNS_ONLY_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/run-history-tables-dropped-api")
        [ "${MOCK_RUN_HISTORY_TABLES_DROPPED_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_RUN_HISTORY_TABLES_DROPPED_COMMIT-$MOCK_RUN_HISTORY_TABLES_DROPPED_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/active-run-retired-columns-dropped-api")
        [ "${MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_COMMIT-$MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/invitation-attempt-storage-independent-api")
        [ "${MOCK_INVITATION_ATTEMPT_STORAGE_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_INVITATION_ATTEMPT_STORAGE_COMMIT-$MOCK_INVITATION_ATTEMPT_STORAGE_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/run-built-in-admissions-independent-api")
        [ "${MOCK_RUN_BUILT_IN_ADMISSIONS_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_RUN_BUILT_IN_ADMISSIONS_COMMIT-$MOCK_RUN_BUILT_IN_ADMISSIONS_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/chat-event-v9-release-2-api")
        [ "${MOCK_CHAT_EVENT_V9_RELEASE_2_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CHAT_EVENT_V9_RELEASE_2_COMMIT-$MOCK_CHAT_EVENT_V9_RELEASE_2_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/ios-live-activities-independent-api")
        [ "${MOCK_IOS_LIVE_ACTIVITIES_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_IOS_LIVE_ACTIVITIES_COMMIT-$MOCK_IOS_LIVE_ACTIVITIES_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/chat-thread-remote-toggles-independent-api")
        [ "${MOCK_CHAT_THREAD_REMOTE_TOGGLES_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CHAT_THREAD_REMOTE_TOGGLES_COMMIT-$MOCK_CHAT_THREAD_REMOTE_TOGGLES_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/chat-thread-legacy-columns-independent-api")
        [ "${MOCK_CHAT_THREAD_LEGACY_COLUMNS_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CHAT_THREAD_LEGACY_COLUMNS_COMMIT-$MOCK_CHAT_THREAD_LEGACY_COLUMNS_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/chat-thread-framework-session-retired-api")
        [ "${MOCK_CHAT_THREAD_FRAMEWORK_SESSION_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CHAT_THREAD_FRAMEWORK_SESSION_COMMIT-$MOCK_CHAT_THREAD_FRAMEWORK_SESSION_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/billing-ledger-agent-runs-independent-api")
        [ "${MOCK_BILLING_LEDGER_AGENT_RUNS_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_BILLING_LEDGER_AGENT_RUNS_COMMIT-$MOCK_BILLING_LEDGER_AGENT_RUNS_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/connector-resource-split")
        [ "${MOCK_CONNECTOR_RESOURCE_SPLIT_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_CONNECTOR_RESOURCE_SPLIT_COMMIT-$MOCK_CONNECTOR_RESOURCE_SPLIT_FLOOR}"
        ;;
      "origin/main:.github/rollback-floors/guest-storage-output-completion-reader")
        [ "${MOCK_GUEST_STORAGE_COMPLETION_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_GUEST_STORAGE_COMPLETION_READER_COMMIT-6060606060606060606060606060606060606060}"
        ;;
      "origin/main:.github/rollback-floors/run-storage-output-reader")
        [ "${MOCK_RUN_STORAGE_OUTPUT_READER_AVAILABLE:-1}" = "1" ] || exit 128
        printf '%s\n' "${MOCK_RUN_STORAGE_OUTPUT_READER_COMMIT-c0dec0dec0dec0dec0dec0dec0dec0dec0dec0de}"
        ;;
      *)
      printf '[package]\nversion = "%s"\n' "${MOCK_RUNNER_VERSION:-1.2.3}"
        ;;
    esac
    ;;
  rev-list)
    printf 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n'
    ;;
  *)
    echo "unexpected git command: $*" >&2
    exit 2
    ;;
esac
SH

# Reuse the parsed Git stub in-process for the resolver's shell calls, while the
# executable on PATH still handles external callers. The stub assigns no shell
# variables, so replacing subshell exits with function returns avoids thousands
# of forks per suite run without altering resolver state.
git_startup="${tmp_dir}/git-startup.bash"
{
  printf '%s\n' 'git() {'
  sed -e '1,2d' -e 's/\bexit\b/return/g' "${fake_bin}/git"
  printf '%s\n' '}'
} >"$git_startup"

cat >"${fake_bin}/curl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf 'curl %s\n' "$*" >>"$MOCK_BOUNDARY_LOG"
if [ "${MOCK_RUNNER_ASSETS_VALID:-1}" = "1" ]; then
  jq -n --arg version "${MOCK_RUNNER_VERSION:-1.2.3}" '{assets: [
    {name: ("runner-v" + $version + "-aarch64-linux"), digest: ("sha256:" + ("1" * 64))},
    {name: ("runner-v" + $version + "-x86_64-linux")}
  ]}'
else
  jq -n '{assets: [{name: "runner-v1.2.3-aarch64-linux"}]}'
fi
SH

cat >"${fake_bin}/ssh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf 'ssh %s\n' "$*" >>"$MOCK_BOUNDARY_LOG"
if [ "${1:-}" = "-n" ]; then shift; fi
remote=$1
host=${remote#*@}
case "$host" in
  arm-1) printf 'aarch64\n' ;;
  x86-1) printf 'x86_64\n' ;;
  *) exit 255 ;;
esac
SH
chmod +x "${fake_bin}/git" "${fake_bin}/curl" "${fake_bin}/ssh"

run_resolver() {
  local output_file=$1
  shift
  local boundary_log="${CASE_BOUNDARY_LOG:-${tmp_dir}/boundaries.log}"
  : >"$output_file"
  env -i \
    PATH="${fake_bin}:$PATH" \
    BASH_ENV="$git_startup" \
    HOME="${HOME:-/tmp}" \
    AWS_METAL_RUNNER_HOSTS=arm-1,x86-1 \
    GH_TOKEN=test-github-token \
    GITHUB_OUTPUT="$output_file" \
    GITHUB_REPOSITORY=okou-ai/okou \
    METAL_USER=ci \
    MOCK_BOUNDARY_LOG="$boundary_log" \
    MOCK_MODEL_PROVIDER_PLACEHOLDER_READER_FLOOR="$model_provider_placeholder_reader_floor" \
    MOCK_CONNECTOR_RESOURCE_SPLIT_FLOOR="$connector_resource_split_floor" \
    MOCK_RETIRED_BILLING_ISSUANCE_FLOOR="$retired_billing_issuance_floor" \
    MOCK_PI_CODEX_WRITER_RETIRED_FLOOR="$pi_codex_writer_retired_floor" \
    MOCK_PI_ROUTE_CLASS_READER_RETIRED_FLOOR="$pi_route_class_reader_retired_floor" \
    MOCK_ANTIGRAVITY_MEMBER_PROFILES_FLOOR="$antigravity_member_profiles_floor" \
    MOCK_REMOTE_SHELL_COMMAND_TABLES_FLOOR="$remote_shell_command_tables_floor" \
    MOCK_ACTIVE_AGENT_RUNS_ONLY_FLOOR="$active_agent_runs_only_floor" \
    MOCK_RUN_HISTORY_TABLES_DROPPED_FLOOR="$run_history_tables_dropped_floor" \
    MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_FLOOR="$active_run_retired_columns_dropped_floor" \
    MOCK_INVITATION_ATTEMPT_STORAGE_FLOOR="$invitation_attempt_storage_floor" \
    MOCK_RUN_BUILT_IN_ADMISSIONS_FLOOR="$run_built_in_admissions_floor" \
    MOCK_CHAT_EVENT_V9_RELEASE_2_FLOOR="$chat_event_v9_release_2_floor" \
    MOCK_IOS_LIVE_ACTIVITIES_FLOOR="$ios_live_activities_floor" \
    MOCK_CHAT_THREAD_REMOTE_TOGGLES_FLOOR="$chat_thread_remote_toggles_floor" \
    MOCK_CHAT_THREAD_LEGACY_COLUMNS_FLOOR="$chat_thread_legacy_columns_floor" \
    MOCK_CHAT_THREAD_FRAMEWORK_SESSION_FLOOR="$chat_thread_framework_session_floor" \
    MOCK_BILLING_LEDGER_AGENT_RUNS_FLOOR="$billing_ledger_agent_runs_floor" \
    MOCK_DECODED_STORAGE_READER_FLOOR="$decoded_storage_reader_floor" \
    MOCK_RUN_EVENTS_COLUMNS_INDEPENDENT_API="$run_events_columns_independent_api" \
    MOCK_RUNNER_FIREWALL_CATALOG_GET_FLOOR="$runner_firewall_catalog_get_floor" \
    MOCK_RETIRED_REMOTE_STORAGE_FLOOR="$retired_remote_storage_floor" \
    MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_FLOOR="$legacy_remote_auth_retired_api_floor" \
    MOCK_RUNNER_BROWSER_RPC_FLOOR="$runner_browser_rpc_floor" \
    MOCK_ANTIGRAVITY_GUEST_AUTH_FLOOR="$antigravity_guest_auth_floor" \
    MOCK_RUN_EVENTS_FLOOR="$run_events_floor" \
    MOCK_SANDBOX_LEASE_FLOOR="$sandbox_lease_floor" \
    MOCK_API_TASK_FLOOR="$api_task_floor" \
    MOCK_REMOTE_DIRECTORY_API_FLOOR="$remote_directory_api_floor" \
    MOCK_THREAD_NODES_RUNNER_FLOOR="$thread_nodes_runner_floor" \
    MOCK_NODE_V3_CALLERS="$node_v3_callers" \
    MOCK_NODE_V3_HOSTS_FLOOR="$node_v3_hosts_floor" \
    MOCK_NODE_TUNNEL_V2_FLOOR="$node_tunnel_v2_floor" \
    MOCK_DATA_ROUTER_RESPONSE_ID_FLOOR="$data_router_response_id_floor" \
    MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_FLOOR="$connector_diagnostic_targets_floor" \
    MOCK_DESKTOP_MANIFEST_R2_READER_FLOOR="$desktop_manifest_r2_reader_floor" \
    MOCK_DATA_ROUTER_STATELESS_MCP_API_FLOOR="$data_router_stateless_mcp_api_floor" \
    MOCK_HOME_CACHE_CAPACITY_READER_FLOOR="$home_cache_capacity_reader_floor" \
    MOCK_HOME_CACHE_SLIM_METADATA_READER_FLOOR="$home_cache_slim_metadata_reader_floor" \
    MOCK_MEMBER_MEMORY_PROTOCOL_FLOOR="$member_memory_protocol_floor" \
    MOCK_LATER_FEEDBACK_FLOOR="$later_feedback_floor" \
    MOCK_WIDGET_PUSH_COLUMNS_FLOOR="$widget_push_columns_floor" \
    MOCK_AGENT_CONNECTOR_SCHEMA_FLOOR="$agent_connector_schema_floor" \
    MOCK_AGENT_API_PROFILE_FLOOR="$agent_api_profile_floor" \
    MOCK_CONNECTOR_SKILL_VIEW_FLOOR="$connector_skill_view_floor" \
    MOCK_MEMBER_CONNECTOR_POLICY_FLOOR="$member_connector_policy_floor" \
    MOCK_OPTIONAL_STORAGE_MOUNT_PATH_FLOOR="$optional_storage_mount_path_floor" \
    MOCK_FEISHU_ACTIVE_INSTALLATION_API_FLOOR="$feishu_active_installation_api_floor" \
    MOCK_ARTIFACT_URL_SCANNER_FLOOR="$artifact_url_scanner_floor" \
    MOCK_CAMPAIGN_TABLES_DROPPED_FLOOR="$campaign_tables_dropped_floor" \
    MOCK_PHONE_USE_INDEPENDENT_FLOOR="$phone_use_independent_floor" \
    MOCK_SHARED_SUBSCRIPTION_USAGE_FLOOR="$shared_subscription_usage_floor" \
    MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_FLOOR="$official_workflow_bundle_reader_floor" \
    MOCK_REGISTRY_ARCHIVE_READER_FLOOR="$registry_archive_reader_floor" \
    MOCK_STARTUP_INPUTS_FLOOR="$startup_inputs_floor" \
    MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_FLOOR="$template_guidance_bundle_reader_floor" \
    MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_FLOOR="$template_guidance_bundle_writer_floor" \
    MOCK_BUILT_IN_SKILL_CATALOG_API_FLOOR=9d9d9d9d9d9d9d9d9d9d9d9d9d9d9d9d9d9d9d9d \
    MOCK_CONTENT_BUNDLE_REFERENCE_API_FLOOR="$content_bundle_reference_api_floor" \
    TARGET_COMMIT="$target_commit" \
    MOCK_BOUNDARY_FD=7 \
    "$@" \
    bash "$script" 7>>"$boundary_log"
}

resolve_internal_jobs() {
  local jobs="${WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS:-}"
  if [[ "$jobs" =~ ^[1-9][0-9]*$ ]]; then
    printf '%s\n' "$jobs"
    return
  fi
  local cpus=1
  if command -v nproc >/dev/null 2>&1; then
    cpus="$(nproc)"
  fi
  if (( cpus > 4 )); then
    cpus=4
  elif (( cpus < 1 )); then
    cpus=1
  fi
  printf '%s\n' "$cpus"
}

max_jobs="$(resolve_internal_jobs)"
case_index=0

drain_oldest_rejection() {
  local pid="${case_pids[0]}"
  local log="${case_logs[0]}"
  case_pids=("${case_pids[@]:1}")
  case_logs=("${case_logs[@]:1}")
  if ! wait "$pid"; then
    cat "$log" >&2
    exit 1
  fi
}

wait_rejections() {
  while (( ${#case_pids[@]} > 0 )); do
    drain_oldest_rejection
  done
}

# Queue an isolated rejection case for bounded parallel execution.
# Arguments: expected_message forbidden_boundary_regex required_err_substr required_boundary_line [env_overrides...]
queue_rejection() {
  local expected_message=$1
  local forbidden_boundary=$2
  local required_err=$3
  local required_boundary=$4
  shift 4
  case_index=$((case_index + 1))
  local case_dir="${tmp_dir}/case-${case_index}"
  mkdir -p "$case_dir"
  (
    set -euo pipefail
    local output_file="${case_dir}/output"
    local boundary_log="${case_dir}/boundaries.log"
    local err_file="${case_dir}/failure.err"
    : >"$boundary_log"
    if CASE_BOUNDARY_LOG="$boundary_log" run_resolver "$output_file" "$@" >"${case_dir}/failure.out" 2>"$err_file"; then
      fail "expected command to fail: ${expected_message}"
    fi
    if ! grep -q "$expected_message" "$err_file"; then
      cat "$err_file" >&2
      fail "missing failure message: ${expected_message}"
    fi
    if [[ -s "$output_file" ]]; then
      fail "rejected case must not publish outputs: ${expected_message}"
    fi
    if [[ -n "$required_err" ]] && ! grep -Fq "$required_err" "$err_file"; then
      cat "$err_file" >&2
      fail "missing error detail (${required_err}) for: ${expected_message}"
    fi
    if [[ -n "$forbidden_boundary" ]] && grep -Eq "$forbidden_boundary" "$boundary_log"; then
      fail "rejected case crossed forbidden boundary (${forbidden_boundary}): ${expected_message}"
    fi
    if [[ -n "$required_boundary" ]] && ! grep -Fxq "$required_boundary" "$boundary_log"; then
      fail "missing expected boundary (${required_boundary}) for: ${expected_message}"
    fi
  ) >"${case_dir}/worker.log" 2>&1 &
  case_pids+=("$!")
  case_logs+=("${case_dir}/worker.log")
  if (( ${#case_pids[@]} >= max_jobs )); then
    drain_oldest_rejection
  fi
}

assert_failure() {
  local expected_message=$1
  shift
  if "$@" >"${tmp_dir}/failure.out" 2>"${tmp_dir}/failure.err"; then
    fail "expected command to fail: ${expected_message}"
  fi
  if ! grep -q "$expected_message" "${tmp_dir}/failure.err"; then
    cat "${tmp_dir}/failure.err" >&2
    fail "missing failure message: ${expected_message}"
  fi
}

# Reject publishers that could copy an external URL suffix without a preview warning.
for scanner_case in \
  "MOCK_ARTIFACT_URL_SCANNER_TARGET_VALID=0|Rollback API target predates the artifact URL scanner fix" \
  "MOCK_ARTIFACT_URL_SCANNER_AVAILABLE=0|Cannot read the artifact URL scanner rollback floor from main" \
  "MOCK_ARTIFACT_URL_SCANNER_COMMIT=invalid|Missing or invalid artifact URL scanner rollback floor" \
  "MOCK_ARTIFACT_URL_SCANNER_ON_MAIN=0|Artifact URL scanner rollback floor is not on main"; do
  queue_rejection "${scanner_case#*|}" '^(curl|ssh) ' '' '' "${scanner_case%%|*}"
done

# Reject rollback targets that still read or write the dropped campaign tables.
for campaign_case in \
  "MOCK_CAMPAIGN_TABLES_DROPPED_TARGET_VALID=0|Rollback API target predates the campaign table retirement" \
  "MOCK_CAMPAIGN_TABLES_DROPPED_AVAILABLE=0|Cannot read the campaign tables dropped rollback floor from main" \
  "MOCK_CAMPAIGN_TABLES_DROPPED_COMMIT=invalid|Missing or invalid campaign tables dropped rollback floor" \
  "MOCK_CAMPAIGN_TABLES_DROPPED_ON_MAIN=0|Campaign tables dropped rollback floor is not on main"; do
  queue_rejection "${campaign_case#*|}" '^(curl|ssh) ' '' '' "${campaign_case%%|*}"
done

for phone_use_case in \
  "MOCK_PHONE_USE_INDEPENDENT_TARGET_VALID=0|Rollback API target predates Phone Use retirement" \
  "MOCK_PHONE_USE_INDEPENDENT_AVAILABLE=0|Cannot read the Phone Use API rollback floor from main" \
  "MOCK_PHONE_USE_INDEPENDENT_COMMIT=invalid|Missing or invalid Phone Use API rollback floor" \
  "MOCK_PHONE_USE_INDEPENDENT_ON_MAIN=0|Phone Use API rollback floor is not on main"; do
  queue_rejection "${phone_use_case#*|}" '^(curl|ssh) ' '' '' "${phone_use_case%%|*}"
done

for usage_case in \
  "MOCK_SHARED_SUBSCRIPTION_USAGE_TARGET_VALID=0|Rollback API target predates shared subscription usage" \
  "MOCK_SHARED_SUBSCRIPTION_USAGE_AVAILABLE=0|Cannot read the shared subscription usage API rollback floor from main" \
  "MOCK_SHARED_SUBSCRIPTION_USAGE_COMMIT=invalid|Missing or invalid shared subscription usage API rollback floor" \
  "MOCK_SHARED_SUBSCRIPTION_USAGE_ON_MAIN=0|Shared subscription usage API rollback floor is not on main"; do
  queue_rejection "${usage_case#*|}" '^(curl|ssh) ' '' '' "${usage_case%%|*}"
done

# Identity constraints require the prepared writer, including during rollback.
# Representative git-log loader error matrix: invalid history and old writers
# must fail before any provider or host access.
for identity_case in \
  "MOCK_CONNECTOR_IDENTITY_PREPARATION_AVAILABLE=0|Cannot resolve the merged Connector identity writer preparation on main" \
  "MOCK_CONNECTOR_IDENTITY_PREPARATION_COMMIT=|Cannot resolve the merged Connector identity writer preparation on main" \
  "MOCK_CONNECTOR_IDENTITY_PREPARATION_COMMIT=invalid|Cannot resolve the merged Connector identity writer preparation on main" \
  "MOCK_CONNECTOR_IDENTITY_PREPARATION_VALID=0|Rollback target predates Connector identity writer preparation"; do
  queue_rejection "${identity_case#*|}" '^(curl|ssh) ' '' '' "${identity_case%%|*}"
done

# The deployed preparation is a valid target even though it predates activation.
: >"${tmp_dir}/boundaries.log"
run_resolver "${tmp_dir}/connector-identity-exact.output" \
  "MOCK_CONNECTOR_IDENTITY_PREPARATION_COMMIT=${target_commit}" >"${tmp_dir}/connector-identity-exact.log"
grep -Fxq "target_commit=${target_commit}" "${tmp_dir}/connector-identity-exact.output" || fail "exact identity preparation must remain eligible"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1634_connector_identity_writer_preparation.sql" "${tmp_dir}/boundaries.log" || fail "identity floor must use the preparation's first-parent main history"
grep -Fxq "git merge-base --is-ancestor ${target_commit} ${target_commit}" "${tmp_dir}/boundaries.log" || fail "exact preparation must be checked against the requested target"

# Staff activation must not select an API or Runner without the separately
# deployed readers, even when the other artifact contains them.
# Expansion leaves the outgoing API eligible. Once two archive-capable API tags
# exist, cleanup can have run and every rollback must preserve archive reads.
: >"${tmp_dir}/boundaries.log"
run_resolver "${tmp_dir}/proactive-history-first.output" MOCK_PROACTIVE_READER_RELEASES=1 MOCK_PROACTIVE_HISTORY_READER_VALID=0 >"${tmp_dir}/proactive-history-first.log"
queue_rejection "Rollback target predates archived proactive workflow history" '' '' '' \
  MOCK_PROACTIVE_READER_RELEASES=2 MOCK_PROACTIVE_HISTORY_READER_VALID=0

queue_rejection "Rollback target predates staff Single Agent preparation" '^(curl|ssh) ' '' '' \
  MOCK_STAFF_SINGLE_AGENT_API_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates staff Single Agent preparation" '^ssh |releases/tags/' '' '' \
  MOCK_STAFF_SINGLE_AGENT_RUNNER_VALID=0

# A paired rollback must not reintroduce an API without current-content
# downloads or independently restart a Runner that still consumes inline claims.
queue_rejection "Rollback target predates Workflow download preparation" '^(curl|ssh) ' '' '' \
  MOCK_WORKFLOW_DOWNLOAD_API_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates Workflow download preparation" '^ssh |releases/tags/' '' '' \
  MOCK_WORKFLOW_DOWNLOAD_RUNNER_VALID=0

# Publishing DAV catalog rules must not make either independently selected
# rollback artifact unable to read the catalog or bypass the iCloud rollout.
queue_rejection "Rollback target predates DAV connector preparation" '^(curl|ssh) ' '' '' \
  MOCK_DAV_API_READER_VALID=0
queue_rejection "predates DAV firewall method support" '^ssh |releases/tags/' '' '' \
  MOCK_DAV_RUNNER_READER_VALID=0

# Outgoing configuration requests must not overlap a rollback that can adopt
# already-visible custom Agents as the workspace default.
queue_rejection "Rollback target predates immutable default Agent identity" '^(curl|ssh) ' '' '' \
  MOCK_IMMUTABLE_DEFAULT_AGENT_WRITER_TARGET_VALID=0

# App assets no longer accept a full-hash-only creation response.
queue_rejection "Rollback target predates Marketing handoff short-address responses" '^(curl|ssh) ' '' '' \
  MOCK_MARKETING_SHORT_ADDRESS_WRITER_TARGET_VALID=0

# Removing the retired routing variable must not let rollback select a writer
# that can independently fund campaign rewards in App.
queue_rejection "Rollback target cannot preserve sole Marketing reward ownership" '^(curl|ssh) ' '' '' \
  MOCK_MARKETING_REWARD_OWNERSHIP_TARGET_VALID=0

# Current Apps refresh chat indicators only from chatIndicatorsChanged.
queue_rejection "Rollback target predates chat indicator change signals" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_INDICATORS_CHANGED_PUBLISHER_TARGET_VALID=0

# Job-only API readers must be rejected before contacting providers or hosts.
for workflow_task_reader_case in \
  "MOCK_WORKFLOW_TASK_FACT_READER_COMMIT=|Cannot resolve the merged Workflow task-fact reader on main" \
  "MOCK_WORKFLOW_TASK_FACT_READER_COMMIT=invalid|Cannot resolve the merged Workflow task-fact reader on main" \
  "MOCK_WORKFLOW_TASK_FACT_READER_ON_MAIN=0|Workflow task-fact reader rollback floor is not on main" \
  "MOCK_WORKFLOW_TASK_FACT_READER_TARGET_VALID=0|Rollback target predates the Workflow task-fact reader"; do
  queue_rejection "${workflow_task_reader_case#*|}" '^(curl|ssh) ' '' '' "${workflow_task_reader_case%%|*}"
done

# Representative git-show API floor loader error matrix (missing/malformed/off-main/old-target).
# The template reader case below also covers an empty floor file.
for home_cache_case in \
  "MOCK_HOME_CACHE_CAPACITY_READER_AVAILABLE=0|Cannot read the home cache capacity reader rollback floor from main" \
  "MOCK_HOME_CACHE_CAPACITY_READER_COMMIT=not-a-commit|Missing or invalid home cache capacity reader rollback floor" \
  "MOCK_HOME_CACHE_CAPACITY_READER_ON_MAIN=0|Home cache capacity reader rollback floor is not on main" \
  "MOCK_HOME_CACHE_CAPACITY_READER_TARGET_VALID=0|Rollback target predates the home cache capacity reader"; do
  queue_rejection "${home_cache_case#*|}" '^(curl|ssh) ' '' '' "${home_cache_case%%|*}"
done

# Representative git-show Runner floor loader error matrix (missing/malformed/off-main).
for data_router_case in \
  "MOCK_DATA_ROUTER_RESPONSE_ID_AVAILABLE=0|Cannot read the Data Router response ID rollback floor from main" \
  "MOCK_DATA_ROUTER_RESPONSE_ID_COMMIT=invalid|Missing or invalid Data Router response ID rollback floor" \
  "MOCK_DATA_ROUTER_RESPONSE_ID_ON_MAIN=0|Data Router response ID rollback floor is not on main"; do
  queue_rejection "${data_router_case#*|}" '^(curl|ssh) ' '' '' "${data_router_case%%|*}"
done

# Reject the old protocol in both a paired rollback and a compatible API target
# whose independently resolved Runner artifact still predates response tracking.
for data_router_api_target in bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb "$target_commit"; do
  queue_rejection "Runner release runner-rs-v0.237.7 predates Data Router response ID tracking" \
    '^ssh |releases/tags/' '' '' \
    "TARGET_COMMIT=${data_router_api_target}" MOCK_RUNNER_VERSION=0.237.7 \
    MOCK_DATA_ROUTER_RESPONSE_ID_RUNNER_VALID=0
done

# The first Runner release containing #43113 remains eligible.
run_resolver "${tmp_dir}/data-router-compatible.output" MOCK_RUNNER_VERSION=0.237.8 \
  >"${tmp_dir}/data-router-compatible.log"
grep -Fxq 'runner_version=0.237.8' "${tmp_dir}/data-router-compatible.output" || fail "compatible Data Router Runner must remain eligible"

# Current-main policy must reject pre-preparation APIs and Runners before provider or host access.
queue_rejection "Rollback target predates the Desktop manifest R2 reader" '^(curl|ssh) ' '' '' \
  MOCK_DESKTOP_MANIFEST_R2_READER_TARGET_VALID=0
queue_rejection "Rollback target predates the Data Router stateless MCP requests" '^(curl|ssh) ' '' '' \
  MOCK_DATA_ROUTER_STATELESS_MCP_API_TARGET_VALID=0
queue_rejection "Rollback target predates Custom/Atom issuance retirement" '^(curl|ssh) ' '' '' \
  MOCK_RETIRED_BILLING_ISSUANCE_TARGET_VALID=0
queue_rejection "Rollback target predates the Pi Codex writer retirement" '^(curl|ssh) ' '' '' \
  MOCK_PI_CODEX_WRITER_RETIRED_TARGET_VALID=0
queue_rejection "Pi Codex writer retirement rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_PI_CODEX_WRITER_RETIRED_ON_MAIN=0
queue_rejection "Cannot read the Pi Codex writer retirement rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_PI_CODEX_WRITER_RETIRED_AVAILABLE=0
queue_rejection "Rollback target predates the Pi route class reader retirement" '^(curl|ssh) ' '' '' \
  MOCK_PI_ROUTE_CLASS_READER_RETIRED_TARGET_VALID=0
queue_rejection "Pi route class reader retirement rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_PI_ROUTE_CLASS_READER_RETIRED_ON_MAIN=0
queue_rejection "Cannot read the Pi route class reader retirement rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_PI_ROUTE_CLASS_READER_RETIRED_AVAILABLE=0
queue_rejection "Rollback target predates the Antigravity member profiles retirement" '^(curl|ssh) ' '' '' \
  MOCK_ANTIGRAVITY_MEMBER_PROFILES_TARGET_VALID=0
queue_rejection "Antigravity member profiles rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_ANTIGRAVITY_MEMBER_PROFILES_ON_MAIN=0
queue_rejection "Cannot read the Antigravity member profiles rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_ANTIGRAVITY_MEMBER_PROFILES_AVAILABLE=0
queue_rejection "Missing or invalid Antigravity member profiles rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_ANTIGRAVITY_MEMBER_PROFILES_COMMIT=not-a-commit
queue_rejection "Rollback target predates the remote shell command table retirement" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_SHELL_COMMAND_TABLES_TARGET_VALID=0
queue_rejection "Remote shell command tables rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_SHELL_COMMAND_TABLES_ON_MAIN=0
queue_rejection "Cannot read the remote shell command tables rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_SHELL_COMMAND_TABLES_AVAILABLE=0
queue_rejection "Missing or invalid remote shell command tables rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_SHELL_COMMAND_TABLES_COMMIT=not-a-commit
queue_rejection "Rollback target predates the active_agent_runs read cutover" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_AGENT_RUNS_ONLY_TARGET_VALID=0
queue_rejection "Active-agent-runs-only rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_AGENT_RUNS_ONLY_ON_MAIN=0
queue_rejection "Cannot read the active-agent-runs-only rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_AGENT_RUNS_ONLY_AVAILABLE=0
queue_rejection "Missing or invalid active-agent-runs-only rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_AGENT_RUNS_ONLY_COMMIT=not-a-commit
queue_rejection "Rollback target predates the agent_runs and chat_output_materializations drop" '^(curl|ssh) ' '' '' \
  MOCK_RUN_HISTORY_TABLES_DROPPED_TARGET_VALID=0
queue_rejection "Run-history-tables-dropped rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_RUN_HISTORY_TABLES_DROPPED_ON_MAIN=0
queue_rejection "Cannot read the run-history-tables-dropped rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_RUN_HISTORY_TABLES_DROPPED_AVAILABLE=0
queue_rejection "Missing or invalid run-history-tables-dropped rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_RUN_HISTORY_TABLES_DROPPED_COMMIT=not-a-commit
queue_rejection "Rollback target predates the retired active_agent_runs column drop" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_TARGET_VALID=0
queue_rejection "Active-run-retired-columns-dropped rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_ON_MAIN=0
queue_rejection "Cannot read the active-run-retired-columns-dropped rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_AVAILABLE=0
queue_rejection "Missing or invalid active-run-retired-columns-dropped rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_COMMIT=not-a-commit
queue_rejection "Rollback target predates the invitation-attempt storage retirement" '^(curl|ssh) ' '' '' \
  MOCK_INVITATION_ATTEMPT_STORAGE_TARGET_VALID=0
queue_rejection "Invitation-attempt storage rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_INVITATION_ATTEMPT_STORAGE_ON_MAIN=0
queue_rejection "Cannot read the invitation-attempt storage rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_INVITATION_ATTEMPT_STORAGE_AVAILABLE=0
queue_rejection "Missing or invalid invitation-attempt storage rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_INVITATION_ATTEMPT_STORAGE_COMMIT=not-a-commit
queue_rejection "Rollback target predates the Run built-in admissions retirement" '^(curl|ssh) ' '' '' \
  MOCK_RUN_BUILT_IN_ADMISSIONS_TARGET_VALID=0
queue_rejection "Run built-in admissions rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_RUN_BUILT_IN_ADMISSIONS_ON_MAIN=0
queue_rejection "Cannot read the Run built-in admissions rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_RUN_BUILT_IN_ADMISSIONS_AVAILABLE=0
queue_rejection "Missing or invalid Run built-in admissions rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_RUN_BUILT_IN_ADMISSIONS_COMMIT=not-a-commit
queue_rejection "Rollback target predates Chat Event V9 Release 2" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_EVENT_V9_RELEASE_2_TARGET_VALID=0
queue_rejection "Chat Event V9 Release 2 rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_EVENT_V9_RELEASE_2_ON_MAIN=0
queue_rejection "Cannot read the Chat Event V9 Release 2 rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_EVENT_V9_RELEASE_2_AVAILABLE=0
queue_rejection "Missing or invalid Chat Event V9 Release 2 rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_EVENT_V9_RELEASE_2_COMMIT=not-a-commit
queue_rejection "Rollback target predates the iOS Live Activities retirement" '^(curl|ssh) ' '' '' \
  MOCK_IOS_LIVE_ACTIVITIES_TARGET_VALID=0
queue_rejection "iOS Live Activities rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_IOS_LIVE_ACTIVITIES_ON_MAIN=0
queue_rejection "Cannot read the iOS Live Activities rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_IOS_LIVE_ACTIVITIES_AVAILABLE=0
queue_rejection "Missing or invalid iOS Live Activities rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_IOS_LIVE_ACTIVITIES_COMMIT=not-a-commit
queue_rejection "Rollback target predates the chat-thread remote toggles retirement" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_REMOTE_TOGGLES_TARGET_VALID=0
queue_rejection "Chat-thread remote toggles rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_REMOTE_TOGGLES_ON_MAIN=0
queue_rejection "Cannot read the chat-thread remote toggles rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_REMOTE_TOGGLES_AVAILABLE=0
queue_rejection "Missing or invalid chat-thread remote toggles rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_REMOTE_TOGGLES_COMMIT=not-a-commit
queue_rejection "Rollback target predates the chat-thread legacy columns retirement" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_LEGACY_COLUMNS_TARGET_VALID=0
queue_rejection "Chat-thread legacy columns rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_LEGACY_COLUMNS_ON_MAIN=0
queue_rejection "Cannot read the chat-thread legacy columns rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_LEGACY_COLUMNS_AVAILABLE=0
queue_rejection "Missing or invalid chat-thread legacy columns rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_LEGACY_COLUMNS_COMMIT=not-a-commit
queue_rejection "Rollback target predates the chat-thread framework session retirement" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_FRAMEWORK_SESSION_TARGET_VALID=0
queue_rejection "Chat-thread framework session rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_FRAMEWORK_SESSION_ON_MAIN=0
queue_rejection "Cannot read the chat-thread framework session rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_FRAMEWORK_SESSION_AVAILABLE=0
queue_rejection "Missing or invalid chat-thread framework session rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_CHAT_THREAD_FRAMEWORK_SESSION_COMMIT=not-a-commit
queue_rejection "Rollback target predates the billing-ledger agent_runs decoupling" '^(curl|ssh) ' '' '' \
  MOCK_BILLING_LEDGER_AGENT_RUNS_TARGET_VALID=0
queue_rejection "Billing-ledger agent_runs-independent rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_BILLING_LEDGER_AGENT_RUNS_ON_MAIN=0
queue_rejection "Cannot read the billing-ledger agent_runs-independent rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_BILLING_LEDGER_AGENT_RUNS_AVAILABLE=0
queue_rejection "Missing or invalid billing-ledger agent_runs-independent rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_BILLING_LEDGER_AGENT_RUNS_COMMIT=not-a-commit
queue_rejection "Rollback target predates the Connector resource split" '^(curl|ssh) ' '' '' \
  MOCK_CONNECTOR_RESOURCE_SPLIT_TARGET_VALID=0

# A compatible API does not make an independently selected old Runner safe.
queue_rejection "predates the decoded storage capacity reader" '^ssh |releases/tags/' '' '' \
  MOCK_DECODED_STORAGE_READER_RUNNER_VALID=0

# The exact prepared Runner remains a valid rollback; activation is not the floor.
run_resolver "${tmp_dir}/decoded-reader-exact.output" \
  MOCK_DECODED_STORAGE_READER_COMMIT=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
  >"${tmp_dir}/decoded-reader-exact.log"
[ -s "${tmp_dir}/decoded-reader-exact.output" ] || fail "exact prepared Runner must remain eligible"

# Slim 8-field Home cache metadata.json files survive Runner rollback on disk.
for home_cache_slim_case in \
  "MOCK_HOME_CACHE_SLIM_METADATA_READER_AVAILABLE=0|Cannot read the home cache slim metadata reader rollback floor from main" \
  "MOCK_HOME_CACHE_SLIM_METADATA_READER_COMMIT=|Missing or invalid home cache slim metadata reader rollback floor" \
  "MOCK_HOME_CACHE_SLIM_METADATA_READER_COMMIT=not-a-commit|Missing or invalid home cache slim metadata reader rollback floor" \
  "MOCK_HOME_CACHE_SLIM_METADATA_READER_ON_MAIN=0|Home cache slim metadata reader rollback floor is not on main"; do
  queue_rejection "${home_cache_slim_case#*|}" '^(curl|ssh) ' '' '' "${home_cache_slim_case%%|*}"
done

for home_cache_slim_api_target in bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb "$target_commit"; do
  queue_rejection "Runner release runner-rs-v0.272.11 predates the home cache slim metadata reader" \
    '^ssh |releases/tags/' '' '' \
    "TARGET_COMMIT=${home_cache_slim_api_target}" MOCK_RUNNER_VERSION=0.272.11 \
    MOCK_HOME_CACHE_SLIM_METADATA_READER_RUNNER_VALID=0
done

run_resolver "${tmp_dir}/home-cache-slim-exact.output" \
  MOCK_RUNNER_VERSION=0.272.12 \
  MOCK_HOME_CACHE_SLIM_METADATA_READER_COMMIT=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
  >"${tmp_dir}/home-cache-slim-exact.log"
grep -Fxq 'runner_version=0.272.12' "${tmp_dir}/home-cache-slim-exact.output" || fail "Release 1 slim metadata Runner must remain eligible"

queue_rejection "Rollback target predates canonical Connector diagnostic targets" '^(curl|ssh) ' '' '' \
  MOCK_CONNECTOR_DIAGNOSTIC_TARGETS_TARGET_VALID=0

# A compatible API target must resolve its independently compatible Runner tag.
: >"${tmp_dir}/boundaries.log"
output_file="${tmp_dir}/success.output"
run_resolver "$output_file" >"${tmp_dir}/success.log"
grep -Fxq "git merge-base --is-ancestor c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3c1d3 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "descendant API must satisfy the identity writer preparation floor"
grep -Fxq "git show origin/main:.github/rollback-floors/home-cache-capacity-reader" "${tmp_dir}/boundaries.log" || fail "home cache floor must come from current main"
grep -Fxq "git merge-base --is-ancestor ${home_cache_capacity_reader_floor} origin/main" "${tmp_dir}/boundaries.log" || fail "home cache floor must name a merged main commit"
grep -Fxq "git merge-base --is-ancestor ${home_cache_capacity_reader_floor} ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API must accept larger home cache inventories"
grep -Fxq "git show origin/main:.github/rollback-floors/home-cache-slim-metadata-reader" "${tmp_dir}/boundaries.log" || fail "home cache slim metadata floor must come from current main"
grep -Fxq "git merge-base --is-ancestor ${home_cache_slim_metadata_reader_floor} origin/main" "${tmp_dir}/boundaries.log" || fail "home cache slim metadata floor must name a merged main commit"
grep -Fxq "git merge-base --is-ancestor ${home_cache_slim_metadata_reader_floor} bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" "${tmp_dir}/boundaries.log" || fail "selected Runner tag must include the home cache slim metadata reader"
grep -Fxq "git show origin/main:.github/rollback-floors/connector-diagnostic-targets" "${tmp_dir}/boundaries.log" || fail "diagnostic floor must come from current main"
grep -Fxq "git merge-base --is-ancestor ${connector_diagnostic_targets_floor} origin/main" "${tmp_dir}/boundaries.log" || fail "diagnostic floor must name a merged main commit"
grep -Fxq "git merge-base --is-ancestor ${connector_diagnostic_targets_floor} ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API must return canonical diagnostic targets"
grep -Fxq "git show origin/main:.github/rollback-floors/active-run-retired-columns-dropped-api" "${tmp_dir}/boundaries.log" || fail "retired active run column floor must come from current main"
grep -Fxq "git merge-base --is-ancestor ${active_run_retired_columns_dropped_floor} origin/main" "${tmp_dir}/boundaries.log" || fail "retired active run column floor must name a merged main commit"
grep -Fxq "git merge-base --is-ancestor ${active_run_retired_columns_dropped_floor} ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the retired active run column drop floor"
grep -Fxq "git merge-base --is-ancestor e01702c7d762b5d2a76d557db77ccaf19c4f95c8 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must accept structured-only disk telemetry"
grep -Fxq "git merge-base --is-ancestor 625c4607ccdcd2d46a5c7227f61419928035e13f bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" "${tmp_dir}/boundaries.log" || fail "retained Runner artifact must contain the pair-free disk telemetry writer"
grep -Fxq "git merge-base --is-ancestor 5757575757575757575757575757575757575757 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "eligible API artifact must satisfy the canonical VNC producer floor"
grep -Fxq "git merge-base --is-ancestor 52525252525252525252525252525252525252ab ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Workflow namespace preparation floor"
grep -Fxq "git merge-base --is-ancestor 6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a6a ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must satisfy the Pi memory retirement floor"
grep -Fxq "git merge-base --is-ancestor 4558c9fac46ce1a96a25745b477b32b70dab7ae6 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the chat thread draft child-only writer floor"
grep -Fxq "git merge-base --is-ancestor 7a187fa0a3fe2f23a134c7cdff66ee9c7e2bdb38 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the chat thread draft owner key floor"
grep -Fxq "git merge-base --is-ancestor 2222222222222222222222222222222222222222 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the public_brand retirement floor"
grep -Fxq "git merge-base --is-ancestor 3d93ff8d4b4a07a5888e3030e69b340f40da0ad4 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the R2-only chat thread snapshot floor"
grep -Fxq "git merge-base --is-ancestor 3333333333333333333333333333333333333333 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the agent_runs heartbeat column drop floor"
grep -Fxq "git merge-base --is-ancestor 4444444444444444444444444444444444444444 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the personal subscription account-only floor"
grep -Fxq "git merge-base --is-ancestor cdeec36c168636b1a2e510e660eb6139c9c4e07a ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the computer-use audit column cutover floor"
grep -Fxq "git merge-base --is-ancestor 98b5515ae2874128734b19a17b96dc8c6c7afe47 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the chat search GIN maintenance removal floor"
grep -Fxq "git merge-base --is-ancestor ee863a302a6c547f94e50ec4069f70910d68bee2 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the advisory replacement protocol floor"
grep -Fxq "git merge-base --is-ancestor 84ac71914345b8360f3df43cc2cd47f0a8af7a23 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the queued run promotion removal floor"
grep -Fxq "git merge-base --is-ancestor 553fc566b7e9be2cd4a8c1de314d55939b99490a ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the unified chat queue release floor"
grep -Fxq "git merge-base --is-ancestor fd5104417a0cf41116ce9cb9c1aeb2fa3b5e14da ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the runner steer endpoints floor"
grep -Fxq "git merge-base --is-ancestor 45b537a596a153a91b76c3bc7223187840f52775 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the video generation retirement floor"
grep -Fxq "git merge-base --is-ancestor 5555555555555555555555555555555555555555 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the chat thread snapshot JSONB drop floor"
grep -Fxq "git merge-base --is-ancestor 6666666666666666666666666666666666666666 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Stripe Portal purpose-only floor"
grep -Fxq "git merge-base --is-ancestor ab56ab56ab56ab56ab56ab56ab56ab56ab56ab56 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Stripe-only external reward floor"
grep -Fxq "git merge-base --is-ancestor 8888888888888888888888888888888888888888 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the retired preference column drop floor"
grep -Fxq "git merge-base --is-ancestor 1212121212121212121212121212121212121212 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the retired integration agent table drop floor"
grep -Fxq "git merge-base --is-ancestor eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the video model column drop floor"
grep -Fxq "git merge-base --is-ancestor 1313131313131313131313131313131313131313 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the image model thread column drop floor"
grep -Fxq "git merge-base --is-ancestor 1515151515151515151515151515151515151515 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the video entitlement column drop floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1330_drop_retired_model_configuration_columns.sql" "${tmp_dir}/boundaries.log" || fail "retired model configuration floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 1616161616161616161616161616161616161616 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the retired model configuration column drop floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1332_drop_chat_thread_provider_pin_columns.sql" "${tmp_dir}/boundaries.log" || fail "chat thread provider pin floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 1717171717171717171717171717171717171717 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the chat thread provider pin column drop floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1333_drop_dead_model_provider_columns.sql" "${tmp_dir}/boundaries.log" || fail "dead model provider column floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 1818181818181818181818181818181818181818 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the dead model provider column drop floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1334_connector_catalog_release_2_contraction.sql" "${tmp_dir}/boundaries.log" || fail "connector catalog Release 2 floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 1919191919191919191919191919191919191919 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the connector catalog Release 2 floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1338_retire_model_route_state.sql" "${tmp_dir}/boundaries.log" || fail "model route state floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 3737373737373737373737373737373737373737 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the model route state floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1343_retire_pi_stable_context.sql" "${tmp_dir}/boundaries.log" || fail "Pi stable-context retirement floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 3838383838383838383838383838383838383838 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Pi stable-context retirement floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/runtime/org-members-metadata.ts" "${tmp_dir}/boundaries.log" || fail "Native member runtime floor must resolve the canonical preparation on main"
grep -Fxq "git merge-base --is-ancestor 4747474747474747474747474747474747474747 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Native member runtime preparation floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1356_drop_organization_usage_allowance.sql" "${tmp_dir}/boundaries.log" || fail "Usage Allowance floor must resolve the canonical main migration"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1365_tailscale_private_ssh.sql" "${tmp_dir}/boundaries.log" || fail "SSH transport floor must resolve the canonical main migration"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1382_retire_official_result_email_runtime.sql" "${tmp_dir}/boundaries.log" || fail "Official result-email runtime retirement floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 4949494949494949494949494949494949494949 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Official result-email runtime retirement floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1386_drop_official_result_email_storage.sql" "${tmp_dir}/boundaries.log" || fail "Official result-email storage contraction floor must resolve the canonical main migration"
grep -Fxq "git merge-base --is-ancestor 5050505050505050505050505050505050505050 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Official result-email storage contraction floor"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/runtime/agent-session.ts" "${tmp_dir}/boundaries.log" || fail "Session storage-mount floor must resolve the shipped main runtime mapping"
grep -Fxq "git merge-base --is-ancestor 5252525252525252525252525252525252525252 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Session storage-mount runtime floor"
grep -Fxq "git merge-base --is-ancestor 4141414141414141414141414141414141414141 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the Usage Allowance retirement floor"
grep -qx "target_commit=${target_commit}" "$output_file" || fail "missing target commit output"
grep -qx "runner_version=1.2.3" "$output_file" || fail "missing Runner version output"
grep -qx "runner_tag=runner-rs-v1.2.3" "$output_file" || fail "missing retained Runner tag output"
grep -Fxq "git merge-base --is-ancestor 968063848aea8cf54acd6f56facdf7cdcbd79051 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "API target must include the independent finalizing source writer"
grep -Fxq "git merge-base --is-ancestor 430cb92b5431e1554d0a1dceed6d9cfb27762921 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "API target must include the wss_ingress_service_active-free Runner state mapping"
grep -Fxq "git merge-base --is-ancestor b610ff61043274157618e3925b13a66dc56ef84b bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" "${tmp_dir}/boundaries.log" || fail "selected Runner tag must independently include the finalizing source reader"
runner_matrix=$(sed -n 's/^runner_matrix=//p' "$output_file")
jq -e 'length == 2 and .[0].id == "arm64" and .[1].id == "x86_64"' >/dev/null <<<"$runner_matrix" || fail "unexpected Runner matrix"
jq -e '
  .[0].asset_url == "https://github.com/okou-ai/okou/releases/download/runner-rs-v1.2.3/runner-v1.2.3-aarch64-linux"
  and .[0].asset_checksum == ("sha256:" + ("1" * 64))
  and .[1].asset_checksum == ""
' >/dev/null <<<"$runner_matrix" || fail "unexpected Runner asset metadata"

grep -Fxq "git merge-base --is-ancestor a635ec3afa20cdb5df9c8125afe6cec24ef53e16 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the versioned Pi OpenRouter writer floor"
grep -Fxq "git merge-base --is-ancestor b6919718b6d856dfa3a7c500b6e899dd3fde7674 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "compatible API target must pass the model execution capture writer floor"
queue_rejection "Rollback target predates the model execution capture writer" '^(curl|ssh) ' '' '' \
  MOCK_MODEL_EXECUTION_CAPTURE_WRITER_FLOOR_VALID=0
queue_rejection "Rollback target predates the mirror-free custom connector Skill API" '^(curl|ssh) ' '' '' \
  MOCK_CUSTOM_CONNECTOR_SKILL_MIRROR_FREE_API_VALID=0
queue_rejection "Rollback target predates the structured-only disk telemetry reader" \
  '^(curl|ssh|git (show|rev-list)) ' 'e01702c7d762b5d2a76d557db77ccaf19c4f95c8' '' \
  MOCK_STRUCTURED_DISK_READER_FLOOR_VALID=0
queue_rejection "Rollback target predates the independent finalizing source writer" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_FINALIZING_SOURCE_API_WRITER_FLOOR_VALID=0
queue_rejection "Rollback target predates the wss_ingress_service_active-free Runner state mapping" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_RUNNER_STATE_WSS_INGRESS_FREE_FLOOR_VALID=0

# The preparation remains a valid target independently of the later DROP.
run_resolver "${tmp_dir}/managed-data-runtime-exact.output" \
  TARGET_COMMIT=b220a504c5e633de162791f1216c4458188ffe72 \
  >"${tmp_dir}/managed-data-runtime-exact.log"
grep -qx "target_commit=b220a504c5e633de162791f1216c4458188ffe72" \
  "${tmp_dir}/managed-data-runtime-exact.output" || fail "exact Data runtime preparation must remain eligible"

queue_rejection "predates the Run events column-independent API" '^(curl|ssh) ' '' '' \
  MOCK_RUN_EVENTS_COLUMNS_INDEPENDENT_API_VALID=0
queue_rejection "predates Runner firewall catalog GET" '^(curl|ssh) ' '' '' \
  MOCK_RUNNER_FIREWALL_CATALOG_GET_API_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates Runner firewall catalog GET" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_RUNNER_FIREWALL_CATALOG_GET_RUNNER_VALID=0

queue_rejection "Cannot read the retired remote storage rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_RETIRED_REMOTE_STORAGE_AVAILABLE=0
queue_rejection "Missing or invalid retired remote storage rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_RETIRED_REMOTE_STORAGE_COMMIT=not-a-commit
queue_rejection "retired remote storage rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_RETIRED_REMOTE_STORAGE_ON_MAIN=0
queue_rejection "Rollback API target predates remote storage retirement preparation" '^(curl|ssh) ' '' '' \
  MOCK_RETIRED_REMOTE_STORAGE_API_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates remote storage retirement preparation" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_RETIRED_REMOTE_STORAGE_RUNNER_VALID=0
queue_rejection "Cannot read the legacy remote authorization retirement rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_AVAILABLE=0
queue_rejection "Missing or invalid legacy remote authorization retirement rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_COMMIT=not-a-commit
queue_rejection "Legacy remote authorization retirement rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_ON_MAIN=0
queue_rejection "Rollback API target predates legacy remote authorization retirement" '^(curl|ssh) ' '' '' \
  MOCK_LEGACY_REMOTE_AUTH_RETIRED_API_VALID=0
queue_rejection "Cannot read the Runner Browser RPC rollback floor from main" '^(curl|ssh) ' '' '' \
  MOCK_RUNNER_BROWSER_RPC_AVAILABLE=0
queue_rejection "Missing or invalid Runner Browser RPC rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_RUNNER_BROWSER_RPC_COMMIT=not-a-commit
queue_rejection "Runner Browser RPC rollback floor is not on main" '^(curl|ssh) ' '' '' \
  MOCK_RUNNER_BROWSER_RPC_ON_MAIN=0
queue_rejection "Rollback API target predates Runner Browser RPC cutover" '^(curl|ssh) ' '' '' \
  MOCK_RUNNER_BROWSER_RPC_API_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates Runner Browser RPC cutover" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_RUNNER_BROWSER_RPC_RUNNER_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates Antigravity Guest auth synthesis" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_ANTIGRAVITY_GUEST_AUTH_RUNNER_VALID=0

browser_rpc_boundary=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
run_resolver "${tmp_dir}/browser-rpc-exact.output" \
  TARGET_COMMIT="$browser_rpc_boundary" MOCK_RUNNER_BROWSER_RPC_FLOOR="$browser_rpc_boundary" \
  >"${tmp_dir}/browser-rpc-exact.log"
grep -Fxq "target_commit=${browser_rpc_boundary}" "${tmp_dir}/browser-rpc-exact.output" ||
  fail "The exact Runner Browser RPC cutover must remain eligible"

for component in API RUNNER; do
  queue_rejection "predates Run events Release 1" '^curl .*releases/tags/|^ssh ' '' '' \
    "MOCK_RUN_EVENTS_${component}_VALID=0"
  queue_rejection "predates v3 host support" '^curl .*releases/tags/|^ssh ' '' '' \
    "MOCK_NODE_V3_HOSTS_${component}_VALID=0"
  queue_rejection "predates node tunnel v2" '^curl .*releases/tags/|^ssh ' '' '' \
    "MOCK_NODE_TUNNEL_V2_${component}_VALID=0"
done

queue_rejection "Cannot resolve the v3 host floor" '^(curl|ssh) ' '' '' MOCK_NODE_V3_HOSTS_FLOOR=invalid
queue_rejection "Cannot resolve the v3 host floor" '^(curl|ssh) ' '' '' MOCK_NODE_V3_HOSTS_ON_MAIN=0
queue_rejection "Cannot resolve the Sandbox network API floor" '^(curl|ssh) ' '' '' MOCK_SANDBOX_NETWORK_API_COMMIT=
queue_rejection "Cannot resolve the Sandbox network API floor" '^(curl|ssh) ' '' '' MOCK_SANDBOX_NETWORK_API_ON_MAIN=0
queue_rejection "Rollback API requires a Sandbox network capability flag" '^(curl|ssh) ' '' '' MOCK_SANDBOX_NETWORK_API_VALID=0
queue_rejection "Cannot resolve the v3 caller Runner floor" '^curl .*releases/tags/|^ssh ' '' '' MOCK_NODE_V3_CALLERS=invalid
queue_rejection "Cannot resolve the v3 caller Runner floor" '^curl .*releases/tags/|^ssh ' '' '' MOCK_NODE_V3_CALLERS_ON_MAIN=0
queue_rejection "predates v3 callers" '^curl .*releases/tags/|^ssh ' '' '' MOCK_NODE_V3_CALLERS_VALID=0
queue_rejection "Cannot resolve the Thread nodes GA API floor" '^(curl|ssh) ' '' '' \
  MOCK_THREAD_NODES_GA_COMMIT=
queue_rejection "Rollback target predates Thread nodes GA" '^(curl|ssh) ' '' '' \
  MOCK_THREAD_NODES_GA_API_VALID=0
queue_rejection "Cannot resolve the remote audit API floor" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_AUDIT_API_COMMIT=
queue_rejection "Rollback target predates the remote audit App minimum" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_AUDIT_API_VALID=0
queue_rejection "Cannot resolve the sandbox lease independent API floor" '^(curl|ssh) ' '' '' \
  MOCK_SANDBOX_LEASE_FLOOR=invalid
queue_rejection "Cannot resolve the sandbox lease independent API floor" '^(curl|ssh) ' '' '' \
  MOCK_SANDBOX_LEASE_ON_MAIN=0
queue_rejection "Rollback target predates sandbox lease retirement" '^(curl|ssh) ' '' '' \
  MOCK_SANDBOX_LEASE_API_VALID=0
queue_rejection "Cannot resolve the API task retirement floor" '^(curl|ssh) ' '' '' \
  MOCK_API_TASK_AVAILABLE=0
queue_rejection "Cannot resolve the API task retirement floor" '^(curl|ssh) ' '' '' \
  MOCK_API_TASK_FLOOR=invalid
queue_rejection "Cannot resolve the API task retirement floor" '^(curl|ssh) ' '' '' \
  MOCK_API_TASK_ON_MAIN=0
queue_rejection "Rollback target predates API task retirement" '^(curl|ssh) ' '' '' \
  MOCK_API_TASK_VALID=0
queue_rejection "Rollback target predates canonical remote directory kinds" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_DIRECTORY_API_VALID=0
queue_rejection "Cannot resolve the remote directory API floor" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_DIRECTORY_API_AVAILABLE=0
queue_rejection "Cannot resolve the remote directory API floor" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_DIRECTORY_API_FLOOR=invalid
queue_rejection "Cannot resolve the remote directory API floor" '^(curl|ssh) ' '' '' \
  MOCK_REMOTE_DIRECTORY_API_ON_MAIN=0
queue_rejection "Cannot resolve the Thread nodes Runner floor" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_THREAD_NODES_RUNNER_FLOOR=invalid
queue_rejection "requires the retired Thread node selector" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_THREAD_NODES_RUNNER_VALID=0

queue_rejection "predates gzip direct dispatch" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_DIRECT_DISPATCH_GZIP_READER_VALID=0
queue_rejection "predates the independent finalizing source reader" '^curl .*releases/tags/|^ssh ' '' '' \
  MOCK_FINALIZING_SOURCE_RUNNER_READER_FLOOR_VALID=0
queue_rejection "Rollback target predates the Run Storage-output log reader" '^(curl|ssh) ' '' '' \
  MOCK_RUN_STORAGE_OUTPUT_READER_FLOOR_VALID=0
queue_rejection "predates the Guest Storage-output completion writer" '^ssh |releases/tags/' '' '' \
  MOCK_GUEST_STORAGE_COMPLETION_WRITER_FLOOR_VALID=0
queue_rejection "Rollback target predates the Storage debug contract cleanup" '^(curl|ssh) ' \
  '6161616161616161616161616161616161616161' \
  'git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- .github/rollback-floors/storage-debug-contracts' \
  MOCK_STORAGE_DEBUG_CONTRACTS_FLOOR_VALID=0

run_resolver "${tmp_dir}/context-exact.output" "MOCK_STORAGE_DEBUG_CONTRACTS_COMMIT=${target_commit}" >"${tmp_dir}/context-exact.log"
[ -s "${tmp_dir}/context-exact.output" ] || fail "exact context cleanup artifact must remain eligible"

queue_rejection "Rollback target predates the Project wire contract activation" '' '' '' \
  MOCK_PROJECT_WIRE_CONTRACTS_VALID=0
queue_rejection "predates the Project CLI readers" '' '' '' \
  MOCK_PROJECT_RUNNER_READER_VALID=0
queue_rejection "Rollback target predates the Guest Storage-output completion reader" '^(curl|ssh) ' '' '' \
  MOCK_GUEST_STORAGE_COMPLETION_READER_FLOOR_VALID=0
queue_rejection "Rollback target predates the versioned Pi OpenRouter writer" \
  '^(curl|ssh|git (show|rev-list)) ' 'a635ec3afa20cdb5df9c8125afe6cec24ef53e16' '' \
  MOCK_PI_OPENROUTER_VERSIONED_WRITER_FLOOR_VALID=0
queue_rejection "Rollback target predates the chat thread draft child-only writer" \
  '^(curl|ssh|git (show|rev-list)) ' '4558c9fac46ce1a96a25745b477b32b70dab7ae6' '' \
  MOCK_CHAT_THREAD_DRAFT_FLOOR_VALID=0
queue_rejection "Rollback target predates the computer-use audit approval column cutover" \
  '^(curl|ssh|git (show|rev-list)) ' 'cdeec36c168636b1a2e510e660eb6139c9c4e07a' '' \
  MOCK_COMPUTER_USE_AUDIT_FLOOR_VALID=0
queue_rejection "Rollback target predates the chat search GIN maintenance removal" \
  '^(curl|ssh|git (show|rev-list)) ' '98b5515ae2874128734b19a17b96dc8c6c7afe47' '' \
  MOCK_CHAT_SEARCH_GIN_FLOOR_VALID=0
queue_rejection "Rollback target predates the advisory lock replacement protocols" \
  '^(curl|ssh|git (show|rev-list)) ' 'ee863a302a6c547f94e50ec4069f70910d68bee2' '' \
  MOCK_ADVISORY_LOCK_PREPARATION_FLOOR_VALID=0
queue_rejection "Rollback target predates the queued run promotion removal" \
  '^(curl|ssh|git (show|rev-list)) ' '84ac71914345b8360f3df43cc2cd47f0a8af7a23' '' \
  MOCK_QUEUED_RUN_PROMOTION_FLOOR_VALID=0
queue_rejection "Rollback target predates the unified chat queue release" \
  '^(curl|ssh|git (show|rev-list)) ' '553fc566b7e9be2cd4a8c1de314d55939b99490a' '' \
  MOCK_UNIFIED_CHAT_QUEUE_FLOOR_VALID=0
queue_rejection "Rollback target predates the runner steer endpoints" \
  '^(curl|ssh|git (show|rev-list)) ' 'fd5104417a0cf41116ce9cb9c1aeb2fa3b5e14da' '' \
  MOCK_RUNNER_STEER_ENDPOINTS_FLOOR_VALID=0
queue_rejection "Rollback target predates the video generation retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '45b537a596a153a91b76c3bc7223187840f52775' '' \
  MOCK_VIDEO_GENERATION_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the Stripe Portal purpose-only cutover" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_STRIPE_PORTAL_FLOOR_VALID=0
queue_rejection "Rollback target predates the Stripe-only external reward cutover" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_STRIPE_REWARDS_FLOOR_VALID=0
queue_rejection "Cannot resolve the merged Stripe-only external reward cutover" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_STRIPE_REWARDS_COMMIT=
queue_rejection "Rollback target predates the Chat Event schema header retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_CHAT_EVENT_SCHEMA_HEADER_FLOOR_VALID=0
queue_rejection "Rollback target predates the retired preference column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_RETIRED_PREFERENCE_COLUMNS_FLOOR_VALID=0
queue_rejection "Rollback target predates the video model column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_VIDEO_MODEL_COLUMNS_FLOOR_VALID=0
queue_rejection "Rollback target predates the image model thread column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_IMAGE_MODEL_THREAD_COLUMNS_FLOOR_VALID=0
queue_rejection "Rollback target predates the video entitlement column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '1515151515151515151515151515151515151515' '' \
  MOCK_VIDEO_ENTITLEMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the retired model configuration column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '1616161616161616161616161616161616161616' '' \
  MOCK_RETIRED_MODEL_CONFIGURATION_FLOOR_VALID=0
queue_rejection "Rollback target predates the chat thread provider pin column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '1717171717171717171717171717171717171717' '' \
  MOCK_CHAT_THREAD_PROVIDER_PIN_FLOOR_VALID=0
queue_rejection "Rollback target predates the dead model provider column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '1818181818181818181818181818181818181818' '' \
  MOCK_DEAD_MODEL_PROVIDER_COLUMNS_FLOOR_VALID=0
queue_rejection "Rollback target predates the connector catalog Release 2 contraction" \
  '^(curl|ssh|git (show|rev-list)) ' '1919191919191919191919191919191919191919' '' \
  MOCK_CONNECTOR_CATALOG_RELEASE_2_FLOOR_VALID=0
queue_rejection "Rollback target predates the model route state retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '3737373737373737373737373737373737373737' '' \
  MOCK_MODEL_ROUTE_STATE_FLOOR_VALID=0
queue_rejection "Rollback target predates the Pi stable-context retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '3838383838383838383838383838383838383838' '' \
  MOCK_PI_STABLE_CONTEXT_FLOOR_VALID=0
queue_rejection "Rollback target predates the chat thread provenance runtime removal" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_CHAT_THREAD_PROVENANCE_FLOOR_VALID=0
queue_rejection "Rollback target predates the database-only Agent instructions reader" \
  '^(curl|ssh|git rev-list) ' 'b4a90a6b3f79527f91836df6a2bcc8fe81c622e8' '' \
  MOCK_AGENT_INSTRUCTIONS_API_FLOOR_VALID=0
queue_rejection "predates inline Agent instructions" '' '' '' \
  MOCK_AGENT_INSTRUCTIONS_RUNNER_FLOOR_VALID=0
queue_rejection "Rollback target predates immutable content bundle publication" \
  '^(curl|ssh|git rev-list) ' 'fc8f99468cc7946843620ff655ae22c09f9cb2ae' '' \
  MOCK_CONTENT_BUNDLE_API_VALID=0
queue_rejection "predates hash-addressed content bundles" '^ssh ' \
  'fc8f99468cc7946843620ff655ae22c09f9cb2ae' '' \
  MOCK_CONTENT_BUNDLE_RUNNER_VALID=0
queue_rejection "predates bounded content bundle archive delivery" \
  '^ssh |api.github.com/repos/' '' '' \
  MOCK_CONTENT_BUNDLE_ARCHIVE_RUNNER_VALID=0

run_resolver "${tmp_dir}/bundle-archive-older-api.output" MOCK_CONTENT_BUNDLE_ARCHIVE_API_VALID=0 >/dev/null
grep -Fq "target_commit=${target_commit}" "${tmp_dir}/bundle-archive-older-api.output" || fail "older compatible API with corrected Runner must remain eligible"

queue_rejection "Rollback target predates the Workflow namespace preparation" \
  '^(curl|ssh|git (show|rev-list)) ' '52525252525252525252525252525252525252ab' '' \
  MOCK_WORKFLOW_NAME_SCOPES_FLOOR_VALID=0
queue_rejection "Rollback target predates the Computer Use session-only host mapping" \
  '^(curl|ssh|git (show|rev-list)) ' '4545454545454545454545454545454545454545' '' \
  MOCK_COMPUTER_USE_HOST_SESSION_ONLY_FLOOR_VALID=0
queue_rejection "Rollback target predates the Native Morning Brief member runtime preparation" \
  '^(curl|ssh|git (show|rev-list)) ' '4747474747474747474747474747474747474747' '' \
  MOCK_NATIVE_BRIEF_MEMBER_RUNTIME_FLOOR_VALID=0
queue_rejection "Rollback target predates the connector catalog payload-independent API" \
  '^(curl|ssh|git (show|rev-list)) ' '4040404040404040404040404040404040404040' '' \
  MOCK_CONNECTOR_CATALOG_PAYLOAD_INDEPENDENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the Pi debug trace retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '3939393939393939393939393939393939393939' '' \
  MOCK_PI_DEBUG_TRACE_FLOOR_VALID=0
queue_rejection "Rollback target predates the Usage Allowance retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '4141414141414141414141414141414141414141' '' \
  MOCK_USAGE_ALLOWANCE_FLOOR_VALID=0
queue_rejection "Rollback target predates canonical SSH transport" \
  '^(curl|ssh|git (show|rev-list)) ' '4848484848484848484848484848484848484848' '' \
  MOCK_SSH_CANONICAL_TRANSPORT_FLOOR_VALID=0
queue_rejection "Rollback target predates the Official result-email runtime retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '4949494949494949494949494949494949494949' '' \
  MOCK_OFFICIAL_RESULT_EMAIL_RUNTIME_FLOOR_VALID=0
queue_rejection "Rollback target predates the Official result-email storage contraction" \
  '^(curl|ssh|git (show|rev-list)) ' '5050505050505050505050505050505050505050' '' \
  MOCK_OFFICIAL_RESULT_EMAIL_STORAGE_CONTRACTION_FLOOR_VALID=0
queue_rejection "Rollback target predates the Official Workflow storage retirement" '' '' '' \
  MOCK_OFFICIAL_STORAGE_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the Artifact storage retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '1658165816581658165816581658165816581658' '' \
  MOCK_ARTIFACT_STORAGE_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the Workflow backfill runtime retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '1660166016601660166016601660166016601660' '' \
  MOCK_WORKFLOW_BACKFILL_RUNTIME_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the claimed Workflow attachment removal" \
  '^(curl|ssh|git (show|rev-list)) ' '1677167716771677167716771677167716771677' '' \
  MOCK_CLAIMED_WORKFLOW_ATTACHMENT_REMOVAL_FLOOR_VALID=0
queue_rejection "Rollback target predates the Memory version retirement fence" \
  '^(curl|ssh|git (show|rev-list)) ' '1688168816881688168816881688168816881688' '' \
  MOCK_MEMORY_VERSION_RETIREMENT_FENCE_FLOOR_VALID=0
queue_rejection "Rollback target predates the needs_rebind-independent SSH preparation" \
  '^(curl|ssh|git (show|rev-list)) ' '5151515151515151515151515151515151515151' '' \
  MOCK_SSH_NEEDS_REBIND_INDEPENDENT_FLOOR_VALID=0

# The producer artifact itself is eligible, as well as the descendant covered
# by the ordinary successful resolver case above.
: >"${tmp_dir}/boundaries.log"
run_resolver "${tmp_dir}/vnc-canonical-exact.output" "MOCK_VNC_CANONICAL_METADATA_COMMIT=${target_commit}" >"${tmp_dir}/vnc-canonical-exact.log"
[ -s "${tmp_dir}/vnc-canonical-exact.output" ] || fail "exact VNC producer artifact must remain eligible"
grep -Fxq "git merge-base --is-ancestor ${target_commit} ${target_commit}" "${tmp_dir}/boundaries.log" || fail "exact VNC producer must be checked against the requested artifact"

queue_rejection "Rollback target predates the VNC canonical metadata producer" \
  '^(curl|ssh|git (show|rev-list)) ' '5757575757575757575757575757575757575757' \
  'git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- .github/rollback-floors/vnc-native-networks-canonical-metadata' \
  MOCK_VNC_CANONICAL_METADATA_FLOOR_VALID=0

# Retained Luna image jobs require model-aware API billing on rollback.
queue_rejection "Cannot resolve the merged OpenAI image accounting preparation" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_OPENAI_IMAGE_ACCOUNTING_COMMIT=
queue_rejection "Cannot resolve the merged OpenAI image accounting preparation" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_OPENAI_IMAGE_ACCOUNTING_COMMIT=invalid
queue_rejection "Rollback target predates model-aware OpenAI image accounting" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_OPENAI_IMAGE_ACCOUNTING_VALID=0
run_resolver "${tmp_dir}/openai-image-exact.output" \
  "MOCK_OPENAI_IMAGE_ACCOUNTING_COMMIT=${target_commit}" >"${tmp_dir}/openai-image-exact.log"
[ -s "${tmp_dir}/openai-image-exact.output" ] || fail "exact OpenAI image preparation artifact must remain eligible"

# WeChat retirement rejects incompatible artifacts before provider or host access.
queue_rejection "Rollback target predates the WeChat Workflows-only receiver" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_WECHAT_WORKFLOWS_ONLY_FLOOR_VALID=0
run_resolver "${tmp_dir}/wechat-exact.output" "MOCK_WECHAT_WORKFLOWS_ONLY_COMMIT=${target_commit}" >"${tmp_dir}/wechat-exact.log"
[ -s "${tmp_dir}/wechat-exact.output" ] || fail "exact WeChat cutover artifact must remain eligible"

# A native producer excludes Session-dependent rollback artifacts before any
# deployment/artifact side effects are attempted.
queue_rejection "Rollback target predates native-only Session/Conversation retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '' \
  'git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- .github/rollback-floors/session-conversation-runtime' \
  MOCK_SESSION_CONVERSATION_RUNTIME_FLOOR_VALID=0

queue_rejection "Rollback target predates the Session storage-mount runtime preparation" \
  '^(curl|ssh|git (show|rev-list)) ' '5252525252525252525252525252525252525252' '' \
  MOCK_SESSION_STORAGE_MOUNT_RUNTIME_FLOOR_VALID=0
queue_rejection "Rollback target predates the Chat Event V8 migration" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_CHAT_EVENT_V8_FLOOR_VALID=0
queue_rejection "Rollback target predates the Browser session mutation contract" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_BROWSER_SESSION_MUTATIONS_FLOOR_VALID=0
queue_rejection "Rollback target predates the Run webhook paths" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_RUN_WEBHOOK_PATHS_FLOOR_VALID=0
queue_rejection "Rollback target predates the hosted-site URL routing contract" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_HOSTED_SITE_URL_ROUTING_FLOOR_VALID=0
queue_rejection "Rollback target predates the frozen Desktop migration-hop policy" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_DESKTOP_MIGRATION_HOP_FLOOR_VALID=0
queue_rejection "Rollback target predates the Computer Use command notification contract" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_COMPUTER_USE_COMMAND_NOTIFICATIONS_FLOOR_VALID=0
queue_rejection "Rollback target predates the retired integration agent table drop" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_RETIRED_INTEGRATION_AGENT_TABLES_FLOOR_VALID=0
queue_rejection "Rollback target predates the public_brand retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_PUBLIC_BRAND_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the agent_runs heartbeat column drop" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_AGENT_RUN_HEARTBEAT_DROP_FLOOR_VALID=0
queue_rejection "Rollback target predates the personal subscription account-only store" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_PERSONAL_SUBSCRIPTION_FLOOR_VALID=0
queue_rejection "Rollback target predates the R2-only chat thread snapshot API" \
  '^(curl|ssh|git (show|rev-list)) ' '3d93ff8d4b4a07a5888e3030e69b340f40da0ad4' '' \
  MOCK_CHAT_THREAD_SNAPSHOT_R2_ONLY_FLOOR_VALID=0
queue_rejection "Rollback target predates the chat thread snapshot JSONB drop" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_SNAPSHOT_JSONB_DROP_FLOOR_VALID=0
queue_rejection "Rollback target predates the chat thread draft owner key writer" \
  '^(curl|ssh|git (show|rev-list)) ' '7a187fa0a3fe2f23a134c7cdff66ee9c7e2bdb38' '' \
  MOCK_CHAT_THREAD_DRAFT_OWNER_KEY_FLOOR_VALID=0
queue_rejection "predates structured provider balance failures" \
  '^ssh |api.github.com/repos/.*/releases/tags/' '' '' \
  MOCK_BALANCE_RUNNER_FLOOR_VALID=0
queue_rejection "predates the pair-free disk telemetry writer" \
  '^ssh |api.github.com/repos/.*/releases/tags/' '625c4607ccdcd2d46a5c7227f61419928035e13f' '' \
  MOCK_PAIR_FREE_DISK_WRITER_FLOOR_VALID=0
queue_rejection "predates the Link wallet grant metadata writer" '' '' '' \
  MOCK_LINK_GRANT_WRITER_FLOOR_VALID=0
queue_rejection "predates bundled-only CLI startup" \
  '^ssh |api.github.com/repos/.*/releases/tags/' '' '' \
  MOCK_BUNDLED_CLI_RUNNER_FLOOR_VALID=0
queue_rejection "predates the remote directory reader" \
  '^ssh |api.github.com/repos/.*/releases/tags/' '' '' \
  MOCK_REMOTE_DIRECTORY_READER_VALID=0
queue_rejection "predates the model-provider placeholder cutover" \
  '^ssh |api.github.com/repos/.*/releases/tags/' '' '' \
  MOCK_MODEL_PROVIDER_PLACEHOLDER_RUNNER_VALID=0
queue_rejection "is missing runner-v1.2.3-x86_64-linux" '' '' '' MOCK_RUNNER_ASSETS_VALID=0
queue_rejection "must be a full lowercase SHA-1" '.' '' '' TARGET_COMMIT=not-a-full-sha
queue_rejection "Runner release runner-rs-v1.2.3 predates the blank sandbox status reader" \
  'api.github.com/repos/.*/releases/tags/' '' '' \
  MOCK_BLANK_RUNNER_FLOOR_VALID=0

release_target_script="${tmp_dir}/resolve-release-target.sh"
ruby -e '
  require "json"
  require "yaml"
  workflow = YAML.safe_load(File.read(ARGV[0]), aliases: true)
  release_job = workflow.fetch("jobs").fetch("release-please")
  release_target_step = release_job.fetch("steps").find { |step| step["id"] == "release-target" }
  raise "missing release target resolver step" unless release_target_step

  resolver_env = release_target_step.fetch("env")
  unless resolver_env.keys == ["RELEASE_SHAS"]
    raise "release target resolver environment must contain only RELEASE_SHAS"
  end

  projection = resolver_env.fetch("RELEASE_SHAS")
  projected_paths = projection.scan(/steps\.release\.outputs\[\x27([^\x27]+)--sha\x27\]/).flatten
  output_reference_count = projection.scan(/steps\.release\.outputs/).length
  unless output_reference_count == projected_paths.length
    raise "release bodies, changelogs, and complete outputs must not enter the release target resolver environment"
  end

  # Version-managed private packages do not emit a release SHA or tag.
  configured_paths = JSON.parse(File.read(ARGV[1])).fetch("packages")
    .reject { |_, config| config["skip-github-release"] == true }.keys
  missing_paths = configured_paths - projected_paths
  unknown_paths = projected_paths - configured_paths
  duplicate_paths = projected_paths.group_by(&:itself).select { |_, paths| paths.length > 1 }.keys
  unless missing_paths.empty? && unknown_paths.empty? && duplicate_paths.empty?
    raise "release SHA projection mismatch: missing=#{missing_paths.sort}, unknown=#{unknown_paths.sort}, duplicates=#{duplicate_paths.sort}"
  end

  puts release_target_step.fetch("run")
' \
  "${repo_root}/.github/workflows/release-please.yml" \
  "${repo_root}/release-please-config.json" \
  >"$release_target_script"

release_target=cccccccccccccccccccccccccccccccccccccccc
release_target_output="${tmp_dir}/release-target.output"
RELEASE_SHAS="$(jq -nc --arg target "$release_target" '[null, "", $target, null]')" \
  GITHUB_OUTPUT="$release_target_output" \
  bash "$release_target_script"
grep -qx "sha=${release_target}" "$release_target_output" || fail "release target resolver did not publish the unique release SHA"

missing_release_target_output="${tmp_dir}/missing-release-target.output"
assert_failure \
  "release-please returned no release SHA" \
  env \
  RELEASE_SHAS='["", ""]' \
  GITHUB_OUTPUT="$missing_release_target_output" \
  bash "$release_target_script"
[ ! -s "$missing_release_target_output" ] || fail "missing release SHA must not publish an output"

invalid_release_target_output="${tmp_dir}/invalid-release-target.output"
assert_failure \
  "release-please returned invalid release SHA" \
  env \
  RELEASE_SHAS='["cccccccccccccccccccccccccccccccccccccccc", "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC"]' \
  GITHUB_OUTPUT="$invalid_release_target_output" \
  bash "$release_target_script"
[ ! -s "$invalid_release_target_output" ] || fail "invalid release SHA must not publish an output"

multiple_release_targets=$(jq -nc '[
  "cccccccccccccccccccccccccccccccccccccccc",
  "dddddddddddddddddddddddddddddddddddddddd"
]')
multiple_release_target_output="${tmp_dir}/multiple-release-target.output"
assert_failure \
  "release-please returned multiple release SHAs" \
  env \
  RELEASE_SHAS="$multiple_release_targets" \
  GITHUB_OUTPUT="$multiple_release_target_output" \
  bash "$release_target_script"
[ ! -s "$multiple_release_target_output" ] || fail "ambiguous release SHAs must not publish an output"

release_tags_script="${tmp_dir}/resolve-release-tags.sh"
ruby -e '
  require "json"
  require "yaml"
  workflow = YAML.safe_load(File.read(ARGV[0]), aliases: true)
  release_job = workflow.fetch("jobs").fetch("release-please")
  release_tags_step = release_job.fetch("steps").find { |step| step["id"] == "release-tags" }
  raise "missing current release tag resolver step" unless release_tags_step

  resolver_env = release_tags_step.fetch("env")
  unless resolver_env.keys == ["RELEASE_TAGS", "DESKTOP_RELEASE_CREATED", "DESKTOP_VERSION"]
    raise "release tag resolver environment has unexpected inputs"
  end

  projection = resolver_env.fetch("RELEASE_TAGS")
  projected_paths = projection.scan(/steps\.release\.outputs\[\x27([^\x27]+)--tag_name\x27\]/).flatten
  output_reference_count = projection.scan(/steps\.release\.outputs/).length
  unless output_reference_count == projected_paths.length
    raise "release bodies, changelogs, and complete outputs must not enter the release tag resolver environment"
  end

  # Version-managed private packages do not emit a release SHA or tag.
  configured_paths = JSON.parse(File.read(ARGV[1])).fetch("packages")
    .reject { |_, config| config["skip-github-release"] == true }.keys
  missing_paths = configured_paths - projected_paths
  unknown_paths = projected_paths - configured_paths
  duplicate_paths = projected_paths.group_by(&:itself).select { |_, paths| paths.length > 1 }.keys
  unless missing_paths.empty? && unknown_paths.empty? && duplicate_paths.empty?
    raise "release tag projection mismatch: missing=#{missing_paths.sort}, unknown=#{unknown_paths.sort}, duplicates=#{duplicate_paths.sort}"
  end

  desktop_release_created = "$" + "{{ steps.release.outputs[\x27desktop--release_created\x27] }}"
  desktop_version = "$" + "{{ steps.release.outputs[\x27desktop--version\x27] }}"
  unless resolver_env.fetch("DESKTOP_RELEASE_CREATED") == desktop_release_created &&
      resolver_env.fetch("DESKTOP_VERSION") == desktop_version
    raise "release tag resolver must derive the Okou Desktop tag from the Desktop release outputs"
  end

  puts release_tags_step.fetch("run")
' \
  "${repo_root}/.github/workflows/release-please.yml" \
  "${repo_root}/release-please-config.json" \
  >"$release_tags_script"

release_tags_output="${tmp_dir}/release-tags.output"
RELEASE_TAGS='[null,"","api-v1.2.3","app-v4.5.6"]' \
  DESKTOP_RELEASE_CREATED='' \
  DESKTOP_VERSION='' \
  GITHUB_OUTPUT="$release_tags_output" \
  bash "$release_tags_script"
grep -Fqx 'tags=["api-v1.2.3","app-v4.5.6"]' "$release_tags_output" || \
  fail "release tag resolver did not publish the current release tags"

desktop_release_tags_output="${tmp_dir}/desktop-release-tags.output"
RELEASE_TAGS='["desktop-v4.5.6"]' \
  DESKTOP_RELEASE_CREATED=true \
  DESKTOP_VERSION=4.5.6 \
  GITHUB_OUTPUT="$desktop_release_tags_output" \
  bash "$release_tags_script"
grep -Fqx 'tags=["desktop-v4.5.6","okou-desktop-v4.5.6"]' "$desktop_release_tags_output" || \
  fail "release tag resolver did not publish the derived Okou Desktop tag"

missing_release_tags_output="${tmp_dir}/missing-release-tags.output"
assert_failure \
  "release-please returned no release tag" \
  env \
  RELEASE_TAGS='[null,""]' \
  DESKTOP_RELEASE_CREATED='' \
  DESKTOP_VERSION='' \
  GITHUB_OUTPUT="$missing_release_tags_output" \
  bash "$release_tags_script"
[ ! -s "$missing_release_tags_output" ] || fail "missing release tags must not publish an output"

non_string_release_tags_output="${tmp_dir}/non-string-release-tags.output"
assert_failure \
  "release-please returned non-string release tag" \
  env \
  RELEASE_TAGS='["api-v1.2.3",123]' \
  DESKTOP_RELEASE_CREATED='' \
  DESKTOP_VERSION='' \
  GITHUB_OUTPUT="$non_string_release_tags_output" \
  bash "$release_tags_script"
[ ! -s "$non_string_release_tags_output" ] || fail "non-string release tags must not publish an output"

invalid_release_tags_output="${tmp_dir}/invalid-release-tags.output"
assert_failure \
  "release-please returned invalid release tag" \
  env \
  RELEASE_TAGS='["not-a-version-tag"]' \
  DESKTOP_RELEASE_CREATED='' \
  DESKTOP_VERSION='' \
  GITHUB_OUTPUT="$invalid_release_tags_output" \
  bash "$release_tags_script"
[ ! -s "$invalid_release_tags_output" ] || fail "invalid release tags must not publish an output"

duplicate_release_tags_output="${tmp_dir}/duplicate-release-tags.output"
assert_failure \
  "release-please returned duplicate release tags: api-v1.2.3" \
  env \
  RELEASE_TAGS='["api-v1.2.3","api-v1.2.3"]' \
  DESKTOP_RELEASE_CREATED='' \
  DESKTOP_VERSION='' \
  GITHUB_OUTPUT="$duplicate_release_tags_output" \
  bash "$release_tags_script"
[ ! -s "$duplicate_release_tags_output" ] || fail "duplicate release tags must not publish an output"

ruby - \
  "${repo_root}/.github/workflows/rollback-production.yml" \
  "${repo_root}/.github/workflows/release-please.yml" \
  "${repo_root}/.github/workflows/turbo.yml" <<'RUBY'
  require "yaml"
  rollback_config = YAML.safe_load(File.read(ARGV[0]), aliases: true)
  release_config = YAML.safe_load(File.read(ARGV[1]), aliases: true)
  turbo_config = YAML.safe_load(File.read(ARGV[2]), aliases: true)
  raise "rollback must not use lossy GitHub concurrency" if rollback_config.key?("concurrency")
  raise "release must not use lossy GitHub concurrency" if release_config.key?("concurrency")
  rollback = rollback_config.fetch("jobs")
  release = release_config.fetch("jobs")
  turbo = turbo_config.fetch("jobs")
  canonical_api_backend_source = "$" + "{{ vars.OKOU_API_BACKEND_URL }}"
  release_api_step = release.fetch("promote-api-production").fetch("steps").find do |step|
    step["name"] == "Resolve API production environment"
  end
  raise "missing release API production environment step" unless release_api_step
  release_runner_step = release.fetch("build-runner-production").fetch("steps").find do |step|
    step["name"] == "Build rootfs and snapshot on production hosts"
  end
  raise "missing release Runner build step" unless release_runner_step
  rollback_runner_step = rollback.fetch("rollback-runner").fetch("steps").find do |step|
    step["name"] == "Roll back Runner on production hosts"
  end
  raise "missing production Runner rollback step" unless rollback_runner_step

  selected_api_backend_sources = [
    release_api_step.fetch("with").fetch("api-backend-url"),
    release_runner_step.fetch("env").fetch("API_URL"),
    rollback_runner_step.fetch("env").fetch("API_URL"),
  ]
  unless selected_api_backend_sources == Array.new(3, canonical_api_backend_source)
    raise "production API backend sources must use only the canonical GitHub variable"
  end

  neutral_api_url = "$" + "{API_URL}"
  {
    "release Runner build" => release_runner_step,
    "production Runner rollback" => rollback_runner_step,
  }.each do |boundary, step|
    env = step.fetch("env")
    if env.key?("OKOU_API_BACKEND_URL")
      raise "#{boundary} must retain the neutral API_URL shell boundary"
    end
    unless step.fetch("run").include?("-e \"api_url=#{neutral_api_url}\"")
      raise "#{boundary} must retain the neutral Ansible api_url input"
    end
  end
  raise "rollback resolver must wait for queue" unless rollback.fetch("resolve-target").fetch("needs") == "queue-production-deploy"
  raise "Runner must wait for resolver" unless rollback.fetch("rollback-runner").fetch("needs") == "resolve-target"
  raise "API must wait for resolver" unless rollback.fetch("rollback-api").fetch("needs") == "resolve-target"
  release_job = release.fetch("release-please")
  release_needs = Array(release_job.fetch("needs"))
  raise "release must wait for production queue" unless release_needs.include?("queue-production-deploy")
  raise "release must wait for release detection" unless release_needs.include?("detect-release-commit")
  queue_needs = Array(release.fetch("queue-production-deploy").fetch("needs"))
  raise "production queue must wait for release detection" unless queue_needs.include?("detect-release-commit")
  release_target_output = "$" + "{{ steps.release-target.outputs.sha }}"
  raise "release job must expose the resolved release target" unless release_job.fetch("outputs").fetch("release_target") == release_target_output
  release_tags_output = "$" + "{{ steps.release-tags.outputs.tags }}"
  raise "release job must expose the current release tags" unless release_job.fetch("outputs").fetch("release_tags") == release_tags_output
  raise "release workflow must not use the triggering workflow SHA as a release target" if File.read(ARGV[1]).include?("github.event.workflow_run.head_sha")

  expected_target = "$" + "{{ needs.release-please.outputs.release_target }}"
  expected_tags = "$" + "{{ needs.release-please.outputs.release_tags }}"
  workflow_source = "$" + "{{ github.sha }}"
  # The read-only iOS preparation jobs run while release-please queues.
  # Only publication can use the confirmed target and it must match the build.
  ios_candidate = "$" + "{{ needs.select-ios-archive.outputs.target }}"
  ios_inputs = {"select-ios-archive" => workflow_source, "build-archive" => ios_candidate}
  ios_inputs.each_key do |name|
    job = release.fetch(name)
    unless job.fetch("permissions") == {"contents" => "read"} && !job.key?("environment")
      raise "#{name} must stay read-only outside production"
    end
    checkouts = job.fetch("steps").select { |step| step["uses"].to_s.start_with?("actions/checkout@") }
    unless checkouts.length == 1 && checkouts.first.fetch("with").fetch("persist-credentials") == false
      raise "#{name} must have one checkout without persisted credentials"
    end
  end
  publisher = release.fetch("publish-archive")
  unless publisher.fetch("env").fetch("RELEASE_TARGET") == expected_target &&
      publisher.fetch("steps").first.fetch("env").fetch("SELECTED") == ios_candidate &&
      publisher.fetch("steps").first.fetch("env").fetch("BUILT") == "$" + "{{ needs.build-archive.result }}"
    raise "iOS archive publication must compare the selected build with the resolved release target"
  end
  checkout_ref_exceptions = {
    "queue-production-deploy" => "main",
    "refresh-release-pull-request" => "main",
    "update-rollback-dashboard" => workflow_source,
  }.merge(ios_inputs)
  release.each do |job_name, job|
    checkout_steps = job.fetch("steps", []).select do |step|
      step["uses"].to_s.start_with?("actions/checkout@")
    end
    checkout_steps.each do |checkout_step|
      expected_ref = checkout_ref_exceptions.fetch(job_name, expected_target)
      actual_ref = checkout_step.fetch("with", {})["ref"]
      unless actual_ref == expected_ref
        raise "#{job_name} checkout must use #{expected_ref.inspect}, got #{actual_ref.inspect}"
      end
    end
  end

  host_worker_step = release.fetch("detect-host-worker-deploy-inputs").fetch("steps").find { |step| step["id"] == "detect" }
  raise "Host Worker detection must use the resolved release target" unless host_worker_step.fetch("run").include?("HEAD_SHA=\"#{expected_target}\"")
  host_worker = release.fetch("deploy-host-worker-production")
  unless Array(host_worker.fetch("needs")).include?("promote-api-production") &&
      host_worker.fetch("if").include?("needs.promote-api-production.result == \x27success\x27")
    raise "Host Worker authority must wait for successful API promotion"
  end
  schema_step = release.fetch("deploy-api-schema").fetch("steps").find { |step| step["name"] == "Publish Runtime API Schema" }
  raise "Runtime API Schema must use the resolved release target" unless schema_step.fetch("env").fetch("RELEASE_SHA") == expected_target
  dashboard_step = release.fetch("update-rollback-dashboard").fetch("steps").find { |step| step["name"] == "Update rollback dashboard issue" }
  dashboard_job = release.fetch("update-rollback-dashboard")
  dashboard_needs = Array(dashboard_job.fetch("needs"))
  raise "rollback dashboard must wait for Desktop promotion" unless dashboard_needs.include?("promote-desktop-release")
  dashboard_condition = dashboard_job.fetch("if")
  unless dashboard_condition.include?("needs.release-please.outputs.desktop_release_created != \x27true\x27") &&
      dashboard_condition.include?("needs.promote-desktop-release.result == \x27success\x27")
    raise "rollback dashboard must require successful applicable Desktop promotion"
  end
  raise "rollback dashboard must use the resolved release target" unless dashboard_step.fetch("env").fetch("RELEASE_TARGET") == expected_target
  raise "rollback dashboard must use the current release tags" unless dashboard_step.fetch("env").fetch("RELEASE_TAGS") == expected_tags
  raise "rollback dashboard must pass the current release tags to the helper" unless dashboard_step.fetch("run").include?("\"$RELEASE_TAGS\"")

  artifact_fetch_helper = "fetch-okou-app-artifact.sh"
  release_app_step = release.fetch("promote-app-worker-production").fetch("steps").find { |step| step["id"] == "worker-production" }
  release_app_run = release_app_step.fetch("run")
  raise "release App deployment must use the shared artifact fetcher" unless release_app_run.include?(artifact_fetch_helper)
  raise "release App deployment must not fall back to per-file artifacts" if release_app_run.include?("--recursive")

  api_release_steps = release.fetch("promote-api-production").fetch("steps")
  before = api_release_steps.index { |step| step["id"] == "production-migrations" }
  deploy = api_release_steps.index { |step| step["id"] == "api-worker-deploy" }
  unless before && deploy && before < deploy
    raise "production migrations must finish before API deployment"
  end

  artifact_upload_step = turbo.fetch("deploy-app").fetch("steps").find { |step| step["name"] == "Publish app artifact and immutable assets to R2" }
  script = ".github/scripts/artifacts/upload-okou-app-artifact.sh"
  raise "deploy-app must publish the archive" unless artifact_upload_step.fetch("run").include?(script)
  artifact_upload_run = File.read(File.join(File.dirname(ARGV[0]), "../../", script))
  raise "deploy-app must upload the archived App artifact" unless artifact_upload_run.include?("/dist.tar.gz")
  raise "deploy-app must not upload per-file App artifacts" if artifact_upload_run.include?("aws s3 cp turbo/apps/platform/dist")
RUBY

queue_rejection "Rollback target predates Pi memory storage retirement" '' '' '' \
  MOCK_PI_MEMORY_RETIRED_FLOOR_VALID=0
queue_rejection "Rollback target predates the Stripe invoice-paid automation retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_STRIPE_INVOICE_PAID_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the Run output memory citation retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_RUN_OUTPUT_MEMORY_CITATION_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the retired member preference mapping" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_MEMBER_PREFERENCE_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the retired proactive action preference mapping" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_PROACTIVE_ACTION_PREFERENCE_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates the retired artifacts auto-open preference mapping" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_ARTIFACT_AUTO_OPEN_PREFERENCE_RETIREMENT_FLOOR_VALID=0
queue_rejection "Rollback target predates direct Workflow attachment ownership" '' '' '' \
  MOCK_WORKFLOW_ATTACHMENT_API_VALID=0
queue_rejection "predates verified Workflow attachment delivery" '' '' '' \
  MOCK_WORKFLOW_ATTACHMENT_RUNNER_VALID=0
queue_rejection "Rollback target predates the Workflow publication bridge retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_WORKFLOW_PUBLICATION_BRIDGE_VALID=0

# The prepared release itself remains eligible after table contraction.
: >"${tmp_dir}/boundaries.log"
run_resolver "${tmp_dir}/workflow-publication-bridge-exact.output" \
  "MOCK_WORKFLOW_PUBLICATION_BRIDGE_COMMIT=${target_commit}" >/dev/null
grep -Fq "target_commit=${target_commit}" "${tmp_dir}/workflow-publication-bridge-exact.output" || fail "prepared Workflow API must remain eligible"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- turbo/packages/db/src/migrations/1538_retire_workflow_publication_bridge.sql" "${tmp_dir}/boundaries.log" || fail "Workflow publication bridge floor must use preparation history on current main"

queue_rejection "Rollback target predates the legacy task link reader retirement" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_TASK_LINK_GRANTS_VALID=0

# The prepared release itself remains eligible after table contraction.
: >"${tmp_dir}/boundaries.log"
run_resolver "${tmp_dir}/task-link-exact.output" \
  "MOCK_TASK_LINK_GRANTS_COMMIT=${target_commit}" >/dev/null
grep -Fq "target_commit=${target_commit}" "${tmp_dir}/task-link-exact.output" || fail "prepared task link API must remain eligible"
grep -Fxq "git log --reverse --first-parent --diff-filter=A --format=%H origin/main -- .github/rollback-floors/task-link-grants-independent-api" "${tmp_dir}/boundaries.log" || fail "Task link floor must use preparation history on current main"
queue_rejection "Cannot resolve the merged legacy task link reader retirement" '^(curl|ssh) ' '' '' \
  MOCK_TASK_LINK_GRANTS_COMMIT=invalid

queue_rejection "Rollback target predates explicit Run reference cleanup" '^(curl|ssh) ' '' '' \
  MOCK_RUN_REFERENCE_PREPARATION_VALID=0
queue_rejection "Rollback target predates Official Workflow bundle reader preparation" '^(curl|ssh) ' '' '' \
  MOCK_OFFICIAL_WORKFLOW_BUNDLE_READER_VALID=0
queue_rejection "Rollback target predates anchor-free template diagnostics readers" '^(curl|ssh) ' '' '' \
  MOCK_TEMPLATE_GUIDANCE_BUNDLE_WRITER_VALID=0
# Empty floor file coverage for git-show floor loaders.
queue_rejection "Missing or invalid template guidance bundle reader rollback floor" '^(curl|ssh) ' '' '' \
  MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_COMMIT=
queue_rejection "Rollback target predates on-demand template resolution" '^(curl|ssh) ' '' '' \
  MOCK_TEMPLATE_GUIDANCE_BUNDLE_API_VALID=0
queue_rejection "Rollback API target predates startup inputs" '' '' '' \
  MOCK_STARTUP_INPUTS_API_VALID=0
queue_rejection "predates startup inputs" '' '' '' \
  MOCK_STARTUP_INPUTS_RUNNER_VALID=0
queue_rejection "predates on-demand template resolution" '^ssh |releases/tags/' '' '' \
  MOCK_TEMPLATE_GUIDANCE_BUNDLE_RUNNER_VALID=0

# A main policy update is authoritative even when the selected artifact is old.
: >"${tmp_dir}/boundaries.log"
run_resolver "${tmp_dir}/template-reader-main.output" \
  MOCK_TEMPLATE_GUIDANCE_BUNDLE_READER_COMMIT=6363636363636363636363636363636363636363 \
  >"${tmp_dir}/template-reader-main.log"
grep -Fxq "git merge-base --is-ancestor 6363636363636363636363636363636363636363 ${target_commit}" "${tmp_dir}/boundaries.log" || fail "template API must obey current main's floor"
grep -Fxq "git merge-base --is-ancestor 6363636363636363636363636363636363636363 bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" "${tmp_dir}/boundaries.log" || fail "template Runner must obey current main's floor"

queue_rejection "Rollback target predates independent Registry archive reads" '^(curl|ssh) ' '' '' \
  MOCK_REGISTRY_ARCHIVE_READER_VALID=0
queue_rejection "Rollback target predates manifest-free Official Workflow artifacts" \
  '^(curl|ssh|git (show|rev-list)) ' '' '' \
  MOCK_OFFICIAL_WORKFLOW_ARTIFACT_READER_VALID=0
queue_rejection "Rollback target predates reference-only content bundle claims" \
  '^(curl|ssh|git rev-list) ' '' '' \
  MOCK_CONTENT_BUNDLE_REFERENCE_API_VALID=0
queue_rejection "Rollback target predates Vercel OAuth v2 support" \
  '^(curl|ssh|git rev-list) ' '' '' \
  MOCK_VERCEL_OAUTH_V2_API_VALID=0
queue_rejection "Rollback target predates the Seed Skill bundle-only publisher" \
  '^(curl|ssh|git rev-list) ' '' '' \
  MOCK_SEED_SKILL_BUNDLE_ONLY_API_VALID=0
queue_rejection "Rollback target predates removal of built-in Skill catalog access" \
  '^(curl|ssh|git rev-list) ' '' '' \
  MOCK_BUILT_IN_SKILL_CATALOG_API_VALID=0
queue_rejection "Rollback target predates Connector Skill bundle claim precedence" \
  '^(curl|ssh|git rev-list) ' '' '' \
  MOCK_CONNECTOR_SKILL_BUNDLE_CLAIMS_VALID=0
queue_rejection "Rollback target predates the single-character Skill API reader" \
  '^(curl|ssh|git rev-list) ' '' '' \
  MOCK_SINGLE_CHARACTER_SKILL_API_VALID=0
queue_rejection "predates single-character Skill bundle support" '^ssh ' '' '' \
  MOCK_SINGLE_CHARACTER_SKILL_RUNNER_VALID=0
queue_rejection "Rollback target predates capability-free single-character Skill claims" \
  '^(curl|ssh|git rev-list) ' '' '' \
  MOCK_SINGLE_CHARACTER_SKILL_CAPABILITY_FREE_API_VALID=0
queue_rejection "Rollback target predates Teams identity preparation" '^(curl|ssh) ' '' '' \
  MOCK_TEAMS_IDENTITY_PREPARATION_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates the Teams v2 upload CLI" '^ssh |releases/tags/' '' '' \
  MOCK_TEAMS_UPLOAD_V2_CLI_VALID=0
queue_rejection "Runner release runner-rs-v1.2.3 predates direct debug Axiom delivery" '^ssh |releases/tags/' '' '' \
  MOCK_RUNNER_DIRECT_DEBUG_AXIOM_VALID=0
queue_rejection "Rollback target predates the supported member Memory protocol" '^(curl|ssh) ' '' '' \
  MOCK_MEMBER_MEMORY_PROTOCOL_VALID=0
queue_rejection "Rollback target predates the iOS widget push columns retirement" '^(curl|ssh) ' '' '' \
  MOCK_WIDGET_PUSH_COLUMNS_VALID=0
queue_rejection "Rollback target predates Later suggestion feedback support" '^(curl|ssh) ' '' '' \
  MOCK_LATER_FEEDBACK_TARGET_VALID=0
queue_rejection "Rollback target predates the Agent connector schema retirement" '^(curl|ssh) ' '' '' \
  MOCK_AGENT_CONNECTOR_SCHEMA_VALID=0
queue_rejection "Rollback target predates the Agent API profile retirement" '^(curl|ssh) ' '' '' \
  MOCK_AGENT_API_PROFILE_VALID=0
queue_rejection "Rollback target predates direct Custom Connector Skill publication reads" '^(curl|ssh) ' '' '' \
  MOCK_CONNECTOR_SKILL_VIEW_VALID=0
queue_rejection "Rollback target predates the column-independent Connector account API" '^(curl|ssh) ' '' '' \
  MOCK_MEMBER_CONNECTOR_POLICY_VALID=0
queue_rejection "Rollback API target predates mountPath-free storage output completion requests" '^(curl|ssh) ' '' '' \
  MOCK_OPTIONAL_STORAGE_MOUNT_PATH_VALID=0
queue_rejection "Rollback target predates the agent_run_callbacks table removal" '^(curl|ssh) ' '' '' \
  MOCK_AGENT_RUN_CALLBACKS_CONTRACTION_VALID=0
queue_rejection "Cannot resolve the merged agent_run_callbacks contraction on main" '^(curl|ssh) ' '' '' \
  MOCK_AGENT_RUN_CALLBACKS_CONTRACTION_COMMIT=

# Required connection ownership and active-installation indexes must reject
# incompatible API rollbacks before provider access; broken floors fail closed.
for feishu_floor_case in \
  "MOCK_FEISHU_ACTIVE_INSTALLATION_API_AVAILABLE=0|Cannot read the Feishu active-installation API rollback floor from main" \
  "MOCK_FEISHU_ACTIVE_INSTALLATION_API_COMMIT=invalid|Missing or invalid Feishu active-installation API rollback floor" \
  "MOCK_FEISHU_ACTIVE_INSTALLATION_API_ON_MAIN=0|Feishu active-installation API rollback floor is not on main" \
  "MOCK_FEISHU_ACTIVE_INSTALLATION_API_VALID=0|Rollback API target predates the Feishu account-owned connection writer"; do
  queue_rejection "${feishu_floor_case#*|}" '^(curl|ssh) ' '' '' "${feishu_floor_case%%|*}"
done

: >"${tmp_dir}/boundaries.log"
run_resolver "${tmp_dir}/feishu-preparation-exact.output" \
  "MOCK_FEISHU_ACTIVE_INSTALLATION_API_COMMIT=${target_commit}" >"${tmp_dir}/feishu-preparation-exact.log"
grep -Fxq "target_commit=${target_commit}" "${tmp_dir}/feishu-preparation-exact.output" || fail "prepared installation writer must remain eligible"
grep -Fxq "git show origin/main:.github/rollback-floors/feishu-active-installation-api" "${tmp_dir}/boundaries.log" || fail "installation writer floor must come from current main"
grep -Fxq "git merge-base --is-ancestor ${target_commit} ${target_commit}" "${tmp_dir}/boundaries.log" || fail "prepared installation writer must be checked against the requested target"

wait_rejections

echo "resolve-production-rollback-target tests passed"
