#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
readonly BLANK_SANDBOX_STATUS_READER_COMMIT=febec8a3399be74b0f14a89cb9f42e39dd5ce69f
readonly PROVIDER_BALANCE_FAILURE_COMMIT=0367d976a87fe1251fcb9b6cfe545a8b24e4f2b6
# #43433 publishes each default Agent with its reference and never adopts an
# existing custom Agent. Atomic configuration updates rely on that identity.
readonly IMMUTABLE_DEFAULT_AGENT_WRITER_COMMIT=01d21f7c5857795104c27cd54e724f2ced2d683e
# App saves now require #44980's reserved twelve-character address in responses.
readonly MARKETING_HANDOFF_SHORT_ADDRESS_WRITER_COMMIT=046a7bac03cc5f5a94cc67394756f69be2eaf111
# #48939 makes Marketing the sole campaign owner without the retired routing
# variable. Rollback must preserve that ownership after the variable is removed.
readonly MARKETING_REWARD_OWNERSHIP_COMMIT=d1739bed31dcde34fead64d82e54489fda10549f
# The App refreshes chat indicators only on #45712's chatIndicatorsChanged
# signal; earlier APIs never publish it.
readonly CHAT_INDICATORS_CHANGED_PUBLISHER_COMMIT=ac0609591b2a0a5f159afb50b7561df46a23f6a4
# #40232 installs Pi's runtime with Runner. URL-free APIs cannot serve earlier
# Guests during the Runner-first rollback interval, even for an older API target.
readonly BUNDLED_ONLY_CLI_RUNNER_COMMIT=dfff1605013103371cd90962ee5b54c80fc93140
# Runner can roll back before the API. Its CLI must already read
# standalone and Android connections in the Run directory (#58877).
readonly REMOTE_DIRECTORY_READER_COMMIT=dd2aafc0a6287cf153965e2fda3db78d192781a4
readonly DIRECT_DISPATCH_GZIP_READER_COMMIT=dcb3ce10bce5c4d9e8f7c27586b5ccb876fcf290
readonly MODEL_PROVIDER_PLACEHOLDER_READER_PATH=.github/rollback-floors/model-provider-placeholder-reader
# Project lifecycle events require the CLI reader installed by #44617.
readonly PROJECT_READER_PREPARATION_COMMIT=428f46154beb1a11cdf09f150650c388826e539c
readonly PROJECT_WIRE_CONTRACTS_PATH=.github/rollback-floors/project-wire-contracts
readonly TEAMS_IDENTITY_PREPARATION_PATH=.github/rollback-floors/teams-identity-retirement-preparation
readonly TEAMS_UPLOAD_V2_CLI_PATH=.github/rollback-floors/teams-upload-v2-cli
# #40206 migrates encrypted Link grants before requiring their metadata. Old
# writers must never recreate the retired shape after the migration.
readonly LINK_WALLET_GRANT_WRITER_COMMIT=37e6bb51029f05ff1d7a7a6c28b03f139dfd067c
# Pair-free Guest telemetry can outlive Runner rollback. The receiving API must
# retain #41242's structured-only reader during independent Runner/API rollback.
readonly STRUCTURED_DISK_TELEMETRY_READER_COMMIT=e01702c7d762b5d2a76d557db77ccaf19c4f95c8
# Final receiving cleanup must not restart a Runner whose embedded Guest still
# emits the retired disk pair. Check the selected Runner tag independently.
readonly PAIR_FREE_DISK_TELEMETRY_WRITER_COMMIT=625c4607ccdcd2d46a5c7227f61419928035e13f
# Source-only finalizing readers require an API that always emits the UUID.
readonly FINALIZING_SOURCE_API_WRITER_COMMIT=968063848aea8cf54acd6f56facdf7cdcbd79051
# Runner is selected independently and must understand the source-bearing wire shape.
readonly FINALIZING_SOURCE_RUNNER_READER_COMMIT=b610ff61043274157618e3925b13a66dc56ef84b
# #41808 stopped naming runner_state.wss_ingress_service_active in ORM statements
# and removed every runner_wss_tickets reader and writer. Migrations
# drop_runner_state_wss_ingress and drop_runner_wss_tickets drop that storage,
# so earlier APIs fail Runner state and WSS ticket SQL.
readonly RUNNER_STATE_WSS_INGRESS_FREE_COMMIT=430cb92b5431e1554d0a1dceed6d9cfb27762921
# #42935 removed retired Data job mappings and pricing columns from API SQL.
# The later storage contraction must not restore an API that still names them.
readonly MANAGED_DATA_RUNTIME_RETIREMENT_COMMIT=b220a504c5e633de162791f1216c4458188ffe72
# #42572 removed invoice-paid automation SQL before its dedicated tables retire.
# Preserve the shared Stripe Connect deauthorization receiver from that release.
readonly STRIPE_INVOICE_PAID_RETIREMENT_COMMIT=190cdfba6440b50469117758156616447d707b81
# #43148 removed every citation-table reader and writer before its contraction.
readonly RUN_OUTPUT_MEMORY_CITATION_RETIREMENT_COMMIT=26bacab4693d32e4a4453dce5c84e565d7129b9c
# #43797 stopped naming org_members_metadata.translation_language and
# proactive_planning_enabled. Migration drop_retired_member_preference_columns
# drops them, so earlier APIs fail every member preference statement.
readonly MEMBER_PREFERENCE_RETIREMENT_COMMIT=94389e2203aaa62408b780156c2cf8f9a9cc5414
# #45210 and #45669 stopped naming org_members_metadata.proactive_action_enabled
# and chat_resources_enabled_by_default. Migration
# drop_retired_action_and_artifact_preferences drops both, so earlier APIs fail
# every member preference statement.
readonly PROACTIVE_ACTION_PREFERENCE_RETIREMENT_COMMIT=222d8618346194b5af227c5e147a0076181ee3e0
readonly ARTIFACT_AUTO_OPEN_PREFERENCE_RETIREMENT_COMMIT=11b6837e854dcd643e31ca309b450b7a15a5de37
# DAV catalog rules require #43517's API/Runner method support and rollout.
readonly DAV_FIREWALL_READER_COMMIT=c8de6212dc54a5aae0d4658acf1afa6a35f939ab
# #43667 prepared reference-only Workflow claims and current-content downloads.
# API and Runner can roll back independently; both artifacts must contain it.
readonly WORKFLOW_DOWNLOAD_READER_COMMIT=6fd29050029b5a521f75d0500e9876a11649afe6
# Staff copies retain source packages and already-admitted source namespaces.
# Both independently selected artifacts must retain #46786's compatibility readers.
readonly STAFF_SINGLE_AGENT_READER_COMMIT=eddbe0f4edae253b6a9240e0f312f25b36acad5b
# #36897 made chat_thread_drafts the only draft store and writes user_id on
# every draft row. Migration contract_chat_thread_drafts makes user_id and
# draft_user_message NOT NULL, so earlier APIs fail every draft save.
readonly CHAT_THREAD_DRAFT_CHILD_WRITER_COMMIT=4558c9fac46ce1a96a25745b477b32b70dab7ae6
# #36932 targets the (chat_thread_id, user_id) draft key and stopped mapping the
# chat_threads draft columns. Migration drop_chat_thread_draft_columns makes that
# pair the primary key and drops the columns, so earlier APIs fail draft saves
# and thread inserts.
readonly CHAT_THREAD_DRAFT_OWNER_KEY_COMMIT=7a187fa0a3fe2f23a134c7cdff66ee9c7e2bdb38
# #36984 stopped naming computer_use_command_audit_events.approval_outcome in
# audit INSERT and SELECT. Migration 1263 drops that column, so earlier APIs
# fail every Computer Use audit write.
readonly COMPUTER_USE_AUDIT_WRITER_COMMIT=cdeec36c168636b1a2e510e660eb6139c9c4e07a
# #36990 removed the chat search GIN pending-list maintenance, the only caller of
# public.pgstatginindex. Migration 1265 drops pgstattuple, so earlier APIs fail
# every chat search projection tick.
readonly CHAT_SEARCH_GIN_MAINTENANCE_REMOVAL_COMMIT=98b5515ae2874128734b19a17b96dc8c6c7afe47
# #37076 includes #37057's copy/device/reconciliation protocols and prepares
# SSH credential deletion alongside #37071's exact host-FK error handling.
# Earlier API writers cannot safely overlap their advisory-free replacements.
readonly ADVISORY_LOCK_PREPARATION_COMMIT=ee863a302a6c547f94e50ec4069f70910d68bee2
# #36945 made every non-empty chat thread snapshot response R2-only. API targets
# before it may still return inline data to an old header-less client.
readonly CHAT_THREAD_SNAPSHOT_R2_ONLY_COMMIT=3d93ff8d4b4a07a5888e3030e69b340f40da0ad4
# #37063 removed the last reader of agent_run_queue, which migration 1272
# drops. Earlier APIs still read it while promoting queued runs.
readonly QUEUED_RUN_PROMOTION_REMOVAL_COMMIT=84ac71914345b8360f3df43cc2cd47f0a8af7a23
# #37082 (release 3) moved steering onto chat events and stopped reading and
# writing active_input_deliveries and active_input_delivery_items, which
# migration 1273 drops. Earlier APIs reserve steered input in those tables.
readonly UNIFIED_CHAT_QUEUE_RELEASE_COMMIT=553fc566b7e9be2cd4a8c1de314d55939b99490a
# #37115 (release 4) added the steerable-inputs next and steered endpoints.
# Release 6 Runners and their Guests steer only through them, so an earlier API
# cannot serve a draining release 6 Runner after a rollback.
readonly RUNNER_STEER_ENDPOINTS_COMMIT=fd5104417a0cf41116ce9cb9c1aeb2fa3b5e14da
# #37242 retired video, voice and talking-avatar generation. Later APIs remove
# the completion paths for jobs accepted before it, so an earlier API would
# accept video jobs that can no longer complete after rolling forward.
readonly VIDEO_GENERATION_RETIREMENT_COMMIT=45b537a596a153a91b76c3bc7223187840f52775
# #38096 permanently moved OpenRouter Pi captures to generation 5. Current
# API/Runner/CLI readers no longer execute unversioned contexts, so a rollback
# must not restore the generation 1 writer or its disabled-switch path.
readonly PI_OPENROUTER_VERSIONED_WRITER_COMMIT=a635ec3afa20cdb5df9c8125afe6cec24ef53e16
# #38477 captures personal runtime and independent managed usage provenance.
# Final capture checks reject earlier personal writers; normalized histories
# must never regain selected-dependent usage interpretation after rollback.
readonly MODEL_EXECUTION_CAPTURE_WRITER_COMMIT=b6919718b6d856dfa3a7c500b6e899dd3fde7674
# #38431 removed chat_threads.provenance from runtime and root-schema SQL.
# The later physical contraction cannot serve earlier implicit column lists.
readonly CHAT_THREAD_PROVENANCE_REMOVAL_COMMIT=9fa8da0d3d25e75e0dcfdd3292e1e2bbe6fe262f
readonly PUBLIC_BRAND_RETIREMENT_PATH=turbo/packages/db/src/migrations/1255_retire_public_brand.sql
readonly AGENT_RUN_HEARTBEAT_DROP_PATH=turbo/packages/db/src/migrations/1259_drop_agent_runs_last_heartbeat_at.sql
readonly PERSONAL_SUBSCRIPTION_ACCOUNT_ONLY_PATH=turbo/packages/db/src/migrations/1260_personal_subscription_account_only.sql
readonly CHAT_THREAD_SNAPSHOT_JSONB_DROP_PATH=turbo/packages/db/src/migrations/1261_drop_chat_thread_snapshot_jsonb.sql
readonly STRIPE_PORTAL_PURPOSE_ONLY_PATH=.github/rollback-floors/stripe-portal-purpose-only
readonly STRIPE_ONLY_REWARDS_PATH=.github/rollback-floors/stripe-only-external-rewards
readonly CHAT_EVENT_SCHEMA_HEADER_RETIRED_PATH=.github/rollback-floors/chat-event-schema-header-retired
readonly CHAT_EVENT_V8_PATH=.github/rollback-floors/chat-event-v8
# #41860 always reads Agent instructions from the DB, without the retired
# execution-context marker. Earlier APIs may select the deleted Storage instead.
readonly AGENT_INSTRUCTIONS_DB_ONLY_READER_COMMIT=b4a90a6b3f79527f91836df6a2bcc8fe81c622e8
# #47043's accepted protocol D owns Memory without legacy compatibility SQL.
# Keep rollback at D before the retained Storage/Pi schema can contract.
readonly MEMBER_MEMORY_PROTOCOL_PATH=.github/rollback-floors/member-memory-dual-writer
# #43808 explicitly clears callbacks, queue rows and usage links before Run deletion.
readonly RUN_REFERENCE_PREPARATION_PATH=.github/rollback-floors/run-reference-preparation
# #41393 prepared inline file injection before release 2 emits it.
readonly AGENT_INSTRUCTIONS_RUNNER_READER_COMMIT=da0dc9cd1b21ecdd91200fb1cad8600ee5fdfd29
# #44189 prepared immutable content publishers and the hash-addressed Runner reader.
# Either rollback can finish first, so both artifacts must retain that preparation.
readonly CONTENT_BUNDLE_PREPARATION_COMMIT=fc8f99468cc7946843620ff655ae22c09f9cb2ae
readonly CONTENT_BUNDLE_REFERENCE_ONLY_API_PATH=.github/rollback-floors/content-bundle-reference-only-api
readonly SEED_SKILL_BUNDLE_ONLY_API_PATH=.github/rollback-floors/seed-skill-bundle-only-api
readonly BUILT_IN_SKILL_CATALOG_API_PATH=.github/rollback-floors/built-in-skill-catalog-api
# API 2.100.5 (#49780) is the first released writer and ORM mapping that
# can run after org_custom_connectors.skill_storage_version_id is dropped.
readonly CUSTOM_CONNECTOR_SKILL_MIRROR_FREE_API_COMMIT=ced5af12a0a881d545d7b6f571fb107365ea9c65
readonly CONNECTOR_SKILL_BUNDLE_CLAIMS_PATH=.github/rollback-floors/connector-skill-bundle-claims
readonly SINGLE_CHARACTER_SKILL_READER_PATH=.github/rollback-floors/single-character-skill-bundle-reader
readonly SINGLE_CHARACTER_SKILL_CAPABILITY_FREE_API_PATH=.github/rollback-floors/single-character-skill-capability-free-api
readonly OFFICIAL_WORKFLOW_BUNDLE_READER_PATH=.github/rollback-floors/official-workflow-bundle-reader
readonly REGISTRY_ARCHIVE_READER_PATH=.github/rollback-floors/registry-archive-reader
readonly STARTUP_INPUTS_PATH=.github/rollback-floors/startup-inputs
readonly TEMPLATE_GUIDANCE_BUNDLE_READER_PATH=.github/rollback-floors/template-guidance-bundle-reader
readonly TEMPLATE_GUIDANCE_BUNDLE_WRITER_PATH=.github/rollback-floors/template-guidance-bundle-writer
readonly OFFICIAL_WORKFLOW_ARTIFACT_READER_PATH=turbo/packages/core/src/official-workflow-artifact.ts
readonly CONTENT_BUNDLE_ARCHIVE_READER_PATH=.github/rollback-floors/content-bundle-archive-reader
readonly RUN_EVENTS_COLUMNS_INDEPENDENT_API_PATH=.github/rollback-floors/run-events-columns-independent-api
readonly RUN_EVENTS_RELEASE_1_PATH=.github/rollback-floors/run-events-release-1
readonly RUNNER_DIRECT_DEBUG_AXIOM_PATH=.github/rollback-floors/runner-direct-debug-axiom
readonly RUN_WEBHOOK_PATHS_PATH=.github/rollback-floors/run-mitm-webhooks
readonly BROWSER_SESSION_MUTATIONS_PATH=.github/rollback-floors/browser-session-mutations
readonly HOSTED_SITE_URL_ROUTING_PATH=.github/rollback-floors/hosted-site-url-routing
readonly DESKTOP_MIGRATION_HOP_PATH=turbo/apps/api/src/signals/services/desktop-electron-migration-release.ts
readonly COMPUTER_USE_COMMAND_NOTIFICATIONS_PATH=.github/rollback-floors/computer-use-command-notifications
readonly THREAD_NODES_GA_API_PATH=.github/rollback-floors/thread-nodes-ga-api
readonly SANDBOX_LEASE_INDEPENDENT_API_PATH=.github/rollback-floors/sandbox-lease-independent-api
readonly API_TASK_RETIREMENT_PATH=.github/rollback-floors/api-task-retirement
readonly REMOTE_AUDIT_API_PATH=.github/rollback-floors/remote-audit-host-kinds-api
readonly THREAD_NODES_RUNNER_PATH=.github/rollback-floors/thread-nodes-runner
readonly SANDBOX_NETWORK_API_PATH=.github/rollback-floors/sandbox-network-api
readonly NODE_V3_CALLERS_RUNNER_PATH=.github/rollback-floors/node-v3-callers-runner
readonly NODE_ENDPOINT_API_PATH=turbo/packages/db/src/migrations/1842_retire_host_generation.sql
readonly NODE_V3_HOSTS_PATH=.github/rollback-floors/node-v3-hosts
readonly NODE_TUNNEL_V2_PATH=.github/rollback-floors/node-tunnel-v2
readonly COMPUTER_USE_HOST_SESSION_ONLY_PATH=turbo/packages/db/src/runtime/computer-use-host.ts
readonly NATIVE_BRIEF_MEMBER_RUNTIME_PATH=turbo/packages/db/src/runtime/org-members-metadata.ts
readonly SESSION_STORAGE_MOUNT_RUNTIME_PATH=turbo/packages/db/src/runtime/agent-session.ts
readonly SESSION_CONVERSATION_RUNTIME_PATH=.github/rollback-floors/session-conversation-runtime
readonly WECHAT_WORKFLOWS_ONLY_PATH=.github/rollback-floors/wechat-workflows-only
readonly CONNECTOR_RESOURCE_SPLIT_PATH=.github/rollback-floors/connector-resource-split
readonly VERCEL_OAUTH_V2_API_PATH=.github/rollback-floors/vercel-oauth-v2-api
readonly DRIVE_OAUTH_CLIENT_API_PATH=.github/rollback-floors/drive-oauth-client-api
readonly GMAIL_OAUTH_CLIENT_API_PATH=.github/rollback-floors/gmail-oauth-client-api
readonly RETIRED_BILLING_ISSUANCE_PATH=.github/rollback-floors/retired-billing-issuance
readonly PI_CODEX_WRITER_RETIRED_PATH=.github/rollback-floors/pi-codex-writer-retired
readonly PI_ROUTE_CLASS_READER_RETIRED_PATH=.github/rollback-floors/pi-route-class-reader-retired
readonly ANTIGRAVITY_MEMBER_PROFILES_INDEPENDENT_API_PATH=.github/rollback-floors/antigravity-member-profiles-independent-api
readonly REMOTE_SHELL_COMMAND_TABLES_INDEPENDENT_API_PATH=.github/rollback-floors/remote-shell-command-tables-independent-api
readonly LEGACY_REMOTE_AUTH_RETIRED_API_PATH=.github/rollback-floors/legacy-remote-auth-retired-api
readonly ACTIVE_AGENT_RUNS_ONLY_API_PATH=.github/rollback-floors/active-agent-runs-only-api
readonly RUN_HISTORY_TABLES_DROPPED_API_PATH=.github/rollback-floors/run-history-tables-dropped-api
readonly ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_API_PATH=.github/rollback-floors/active-run-retired-columns-dropped-api
readonly INVITATION_ATTEMPT_STORAGE_INDEPENDENT_API_PATH=.github/rollback-floors/invitation-attempt-storage-independent-api
readonly RUN_BUILT_IN_ADMISSIONS_INDEPENDENT_API_PATH=.github/rollback-floors/run-built-in-admissions-independent-api
readonly CHAT_EVENT_V9_RELEASE_2_API_PATH=.github/rollback-floors/chat-event-v9-release-2-api
readonly IOS_LIVE_ACTIVITIES_INDEPENDENT_API_PATH=.github/rollback-floors/ios-live-activities-independent-api
readonly CHAT_THREAD_REMOTE_TOGGLES_INDEPENDENT_API_PATH=.github/rollback-floors/chat-thread-remote-toggles-independent-api
readonly CHAT_THREAD_LEGACY_COLUMNS_INDEPENDENT_API_PATH=.github/rollback-floors/chat-thread-legacy-columns-independent-api
readonly CHAT_THREAD_FRAMEWORK_SESSION_RETIRED_API_PATH=.github/rollback-floors/chat-thread-framework-session-retired-api
readonly BILLING_LEDGER_AGENT_RUNS_INDEPENDENT_API_PATH=.github/rollback-floors/billing-ledger-agent-runs-independent-api
readonly CONNECTOR_DIAGNOSTIC_TARGETS_PATH=.github/rollback-floors/connector-diagnostic-targets
readonly RUN_STORAGE_OUTPUT_READER_PATH=.github/rollback-floors/run-storage-output-reader
readonly GUEST_STORAGE_OUTPUT_COMPLETION_READER_PATH=.github/rollback-floors/guest-storage-output-completion-reader
readonly DECODED_STORAGE_CAPACITY_READER_PATH=.github/rollback-floors/decoded-storage-capacity-reader
readonly DATA_ROUTER_RESPONSE_ID_PATH=.github/rollback-floors/data-router-response-id
readonly DESKTOP_MANIFEST_R2_READER_PATH=.github/rollback-floors/desktop-manifest-r2-reader
readonly DATA_ROUTER_STATELESS_MCP_API_PATH=.github/rollback-floors/data-router-stateless-mcp-api
readonly HOME_CACHE_CAPACITY_READER_PATH=.github/rollback-floors/home-cache-capacity-reader
readonly HOME_CACHE_SLIM_METADATA_READER_PATH=.github/rollback-floors/home-cache-slim-metadata-reader
readonly WORKFLOW_ATTACHMENTS_DIRECT_PATH=.github/rollback-floors/workflow-attachments-direct
readonly TASK_LINK_GRANTS_INDEPENDENT_PATH=.github/rollback-floors/task-link-grants-independent-api
readonly WORKFLOW_PUBLICATION_BRIDGE_RETIREMENT_PATH=turbo/packages/db/src/migrations/1538_retire_workflow_publication_bridge.sql
readonly STORAGE_DEBUG_CONTRACTS_PATH=.github/rollback-floors/storage-debug-contracts
readonly PI_MEMORY_RETIRED_PATH=.github/rollback-floors/pi-memory-retired
# Completion now accepts only storageOutputs. The selected Runner must embed
# #41742's Guest writer even when its paired API still accepts the old field.
readonly GUEST_STORAGE_OUTPUT_COMPLETION_WRITER_COMMIT=2eff576ad75d328676834643c1380ff35c2297e2
readonly VNC_CANONICAL_METADATA_PATH=.github/rollback-floors/vnc-native-networks-canonical-metadata
readonly WORKFLOW_NAME_SCOPES_PREPARATION_PATH=turbo/packages/db/src/migrations/1375_workflow_name_scopes.sql
readonly RETIRED_PREFERENCE_COLUMNS_DROP_PATH=turbo/packages/db/src/migrations/1274_drop_retired_voice_reasoning_collection_columns.sql
readonly RETIRED_INTEGRATION_AGENT_TABLES_DROP_PATH=turbo/packages/db/src/migrations/1282_drop_retired_integration_agent_tables.sql
readonly VIDEO_MODEL_COLUMNS_DROP_PATH=turbo/packages/db/src/migrations/1283_drop_retired_video_model_columns.sql
readonly IMAGE_MODEL_THREAD_COLUMNS_DROP_PATH=turbo/packages/db/src/migrations/1287_drop_image_model_thread_columns.sql
readonly VIDEO_ENTITLEMENT_DROP_PATH=turbo/packages/db/src/migrations/1315_drop_retired_video_entitlement.sql
readonly RETIRED_MODEL_CONFIGURATION_COLUMNS_DROP_PATH=turbo/packages/db/src/migrations/1330_drop_retired_model_configuration_columns.sql
readonly CHAT_THREAD_PROVIDER_PIN_COLUMNS_DROP_PATH=turbo/packages/db/src/migrations/1332_drop_chat_thread_provider_pin_columns.sql
readonly DEAD_MODEL_PROVIDER_COLUMNS_DROP_PATH=turbo/packages/db/src/migrations/1333_drop_dead_model_provider_columns.sql
readonly CONNECTOR_CATALOG_RELEASE_2_PATH=turbo/packages/db/src/migrations/1334_connector_catalog_release_2_contraction.sql
readonly MODEL_ROUTE_STATE_RETIREMENT_PATH=turbo/packages/db/src/migrations/1338_retire_model_route_state.sql
readonly PI_STABLE_CONTEXT_RETIREMENT_PATH=turbo/packages/db/src/migrations/1343_retire_pi_stable_context.sql
readonly PI_DEBUG_TRACE_RETIREMENT_PATH=turbo/packages/db/src/migrations/1345_outstanding_the_hood.sql
readonly CONNECTOR_CATALOG_PAYLOAD_INDEPENDENT_PATH=turbo/packages/db/src/migrations/1348_connector_catalog_payload_independent_api.sql
readonly USAGE_ALLOWANCE_RETIREMENT_PATH=turbo/packages/db/src/migrations/1356_drop_organization_usage_allowance.sql
readonly SSH_CANONICAL_TRANSPORT_PATH=turbo/packages/db/src/migrations/1365_tailscale_private_ssh.sql
readonly OFFICIAL_RESULT_EMAIL_RUNTIME_RETIREMENT_PATH=turbo/packages/db/src/migrations/1382_retire_official_result_email_runtime.sql
readonly OFFICIAL_RESULT_EMAIL_STORAGE_CONTRACTION_PATH=turbo/packages/db/src/migrations/1386_drop_official_result_email_storage.sql
readonly OFFICIAL_WORKFLOW_STORAGE_RETIREMENT_PATH=turbo/packages/db/src/migrations/1638_retire_official_workflow_installation_state.sql
readonly ARTIFACT_STORAGE_RETIREMENT_PATH=turbo/packages/db/src/migrations/1658_drop_retired_artifact_tables_and_rename_shares.sql
readonly WORKFLOW_BACKFILL_RUNTIME_RETIREMENT_PATH=turbo/packages/db/src/migrations/1660_retire_legacy_workflow_attachment_ownership.sql
readonly CLAIMED_WORKFLOW_ATTACHMENT_REMOVAL_PATH=turbo/packages/db/src/migrations/1677_drop_claimed_workflow_attachment_run_fk.sql
readonly MEMORY_VERSION_RETIREMENT_FENCE_PATH=turbo/packages/db/src/migrations/1688_add_memory_version_retiring_at.sql
readonly CHAT_INSTANT_RETIREMENT_PATH=turbo/packages/db/src/migrations/1806_retire_chat_instant.sql
readonly SSH_NEEDS_REBIND_INDEPENDENT_PATH=turbo/packages/db/src/runtime/ssh-connection.ts
readonly WORKFLOW_TASK_FACT_READER_PATH=.github/rollback-floors/workflow-task-fact-reader-api

fail() {
  echo "::error::$*" >&2
  exit 1
}

require_env() {
  local name=$1
  if [ -z "${!name:-}" ]; then
    fail "Missing required environment variable: ${name}"
  fi
}

for name in \
  AWS_METAL_RUNNER_HOSTS \
  GH_TOKEN \
  GITHUB_OUTPUT \
  GITHUB_REPOSITORY \
  METAL_USER \
  TARGET_COMMIT; do
  require_env "$name"
done

if [[ ! "$TARGET_COMMIT" =~ ^[0-9a-f]{40}$ ]]; then
  fail "target_commit must be a full lowercase SHA-1: ${TARGET_COMMIT}"
fi

git fetch --force --tags origin main
git cat-file -e "${TARGET_COMMIT}^{commit}"
if ! git merge-base --is-ancestor "$TARGET_COMMIT" origin/main; then
  fail "Target commit is not reachable from main: ${TARGET_COMMIT}"
fi
release_tags=$(git tag --points-at "$TARGET_COMMIT" | grep -E -- '-v[0-9]' || true)
if [ -z "$release_tags" ]; then
  fail "Target commit has no release tags: ${TARGET_COMMIT}"
fi

# Draining Runners still need HTTP controls for their active Runs after API rollback.
if ! runner_control_floor=$(git show origin/main:.github/rollback-floors/runner-http-control-api) ||
  [[ ! "$runner_control_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$runner_control_floor" origin/main; then
  fail "Invalid Runner HTTP control API rollback floor on main."
fi
if ! git merge-base --is-ancestor "$runner_control_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates HTTP control delivery to Runners: ${runner_control_floor}."
fi

# Web and Android rely on ordered For You reminders without an opt-in (#60110).
if ! ordered_feed_floor=$(git show origin/main:.github/rollback-floors/ordered-credit-expiry-api) ||
  [[ ! "$ordered_feed_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$ordered_feed_floor" origin/main; then
  fail "Cannot resolve the ordered For You API floor on main."
fi
if ! git merge-base --is-ancestor "$ordered_feed_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates ordered For You reminders: ${ordered_feed_floor}."
fi

if ! git merge-base --is-ancestor "$CUSTOM_CONNECTOR_SKILL_MIRROR_FREE_API_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the mirror-free custom connector Skill API: ${CUSTOM_CONNECTOR_SKILL_MIRROR_FREE_API_COMMIT}."
fi
if ! git merge-base --is-ancestor "$IMMUTABLE_DEFAULT_AGENT_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates immutable default Agent identity: ${IMMUTABLE_DEFAULT_AGENT_WRITER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$MARKETING_HANDOFF_SHORT_ADDRESS_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates Marketing handoff short-address responses: ${MARKETING_HANDOFF_SHORT_ADDRESS_WRITER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$MARKETING_REWARD_OWNERSHIP_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target cannot preserve sole Marketing reward ownership: ${MARKETING_REWARD_OWNERSHIP_COMMIT}."
fi
if ! git merge-base --is-ancestor "$CHAT_INDICATORS_CHANGED_PUBLISHER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates chat indicator change signals: ${CHAT_INDICATORS_CHANGED_PUBLISHER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$STRUCTURED_DISK_TELEMETRY_READER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the structured-only disk telemetry reader: ${STRUCTURED_DISK_TELEMETRY_READER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$FINALIZING_SOURCE_API_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the independent finalizing source writer: ${FINALIZING_SOURCE_API_WRITER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$RUNNER_STATE_WSS_INGRESS_FREE_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the wss_ingress_service_active-free Runner state mapping: ${RUNNER_STATE_WSS_INGRESS_FREE_COMMIT}."
fi

if ! git merge-base --is-ancestor "$MANAGED_DATA_RUNTIME_RETIREMENT_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired Data storage-independent runtime: ${MANAGED_DATA_RUNTIME_RETIREMENT_COMMIT}."
fi

if ! git merge-base --is-ancestor "$STRIPE_INVOICE_PAID_RETIREMENT_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Stripe invoice-paid automation retirement: ${STRIPE_INVOICE_PAID_RETIREMENT_COMMIT}."
fi

if ! git merge-base --is-ancestor "$RUN_OUTPUT_MEMORY_CITATION_RETIREMENT_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Run output memory citation retirement: ${RUN_OUTPUT_MEMORY_CITATION_RETIREMENT_COMMIT}."
fi

if ! git merge-base --is-ancestor "$MEMBER_PREFERENCE_RETIREMENT_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired member preference mapping: ${MEMBER_PREFERENCE_RETIREMENT_COMMIT}."
fi

if ! git merge-base --is-ancestor "$PROACTIVE_ACTION_PREFERENCE_RETIREMENT_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired proactive action preference mapping: ${PROACTIVE_ACTION_PREFERENCE_RETIREMENT_COMMIT}."
fi

if ! git merge-base --is-ancestor "$ARTIFACT_AUTO_OPEN_PREFERENCE_RETIREMENT_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired artifacts auto-open preference mapping: ${ARTIFACT_AUTO_OPEN_PREFERENCE_RETIREMENT_COMMIT}."
fi

if ! git merge-base --is-ancestor "$DAV_FIREWALL_READER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates DAV connector preparation: ${DAV_FIREWALL_READER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$WORKFLOW_DOWNLOAD_READER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates Workflow download preparation: ${WORKFLOW_DOWNLOAD_READER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$STAFF_SINGLE_AGENT_READER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates staff Single Agent preparation: ${STAFF_SINGLE_AGENT_READER_COMMIT}."
fi

# Older releases still read or write agents and cannot serve the contracted schema.
agent_contraction_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- turbo/packages/db/src/migrations/1616_retire_agents_table.sql | sed -n '1p')
if [[ ! "$agent_contraction_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Agent storage contraction on main."
fi
if ! git merge-base --is-ancestor "$agent_contraction_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Agent storage contraction: ${agent_contraction_commit}."
fi

# #54975 stopped all production reads and writes of agent_run_callbacks, and
# migration 1731 drops the table along with its remaining run-history-deletion
# cleanup reference. Earlier APIs still name agent_run_callbacks in SQL.
agent_run_callbacks_contraction_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- turbo/packages/db/src/migrations/1731_drop_agent_run_callbacks.sql | sed -n '1p')
if [[ ! "$agent_run_callbacks_contraction_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged agent_run_callbacks contraction on main."
fi
if ! git merge-base --is-ancestor "$agent_run_callbacks_contraction_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the agent_run_callbacks table removal: ${agent_run_callbacks_contraction_commit}."
fi

# Identity uniqueness outlives the activating API. Earlier writers cannot replace
# a duplicate authorization after its indexes exist. Keep the separately deployed
# preparation eligible by resolving its merged main history, not activation.
if ! connector_identity_preparation_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- turbo/packages/db/src/migrations/1634_connector_identity_writer_preparation.sql | sed -n '1p') ||
  [[ ! "$connector_identity_preparation_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Connector identity writer preparation on main."
fi
if ! git merge-base --is-ancestor "$connector_identity_preparation_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Connector identity writer preparation: ${connector_identity_preparation_commit}."
fi

# Workflows retain the authoritative cursor in Cloudflare. Earlier APIs also
# require the retired SQL ownership marker and cannot serve the contracted schema.
wechat_workflows_only_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$WECHAT_WORKFLOWS_ONLY_PATH" | sed -n '1p')
if [[ ! "$wechat_workflows_only_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged WeChat Workflows-only receiver on main."
fi

# Luna jobs retain their mainline model; older APIs always charge GPT-4.1.
# Resolve the preparation marker on main so squash merges preserve the floor.
openai_image_accounting_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- .github/rollback-floors/openai-image-mainline-accounting-api | sed -n '1p')
if [[ ! "$openai_image_accounting_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged OpenAI image accounting preparation on main."
fi
if ! git merge-base --is-ancestor "$openai_image_accounting_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates model-aware OpenAI image accounting: ${openai_image_accounting_commit}."
fi

# New-only Workflow edits leave legacy Storage packages stale. Resolve the
# merged cutover itself, including squash merges, before any provider access.
workflow_attachments_direct_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$WORKFLOW_ATTACHMENTS_DIRECT_PATH" | sed -n '1p')
if [[ ! "$workflow_attachments_direct_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged direct Workflow attachment runtime on main."
fi
if ! git merge-base --is-ancestor "$workflow_attachments_direct_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates direct Workflow attachment ownership: ${workflow_attachments_direct_commit}."
fi

# #46196 removed publication token/generation reads from Workflow APIs and 026.
# The later contraction drops both tables; resolve the prepared main commit,
# rather than the contraction commit, so compatible earlier artifacts remain valid.
workflow_publication_bridge_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$WORKFLOW_PUBLICATION_BRIDGE_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$workflow_publication_bridge_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Workflow publication bridge retirement on main."
fi
if ! git merge-base --is-ancestor "$workflow_publication_bridge_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Workflow publication bridge retirement: ${workflow_publication_bridge_retirement_commit}."
fi

# Only the prepared API can run after the grant and upload budget tables are dropped.
task_link_grants_independent_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$TASK_LINK_GRANTS_INDEPENDENT_PATH" | sed -n '1p')
if [[ ! "$task_link_grants_independent_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged legacy task link reader retirement on main."
fi
if ! git merge-base --is-ancestor "$task_link_grants_independent_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the legacy task link reader retirement: ${task_link_grants_independent_commit}."
fi

# New Official artifacts omit the definition snapshot. Earlier publishers cannot
# reconstruct their recorded digest during synchronization. Resolve the actual
# squash-merged reader rather than a branch-only commit.
official_workflow_artifact_reader_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$OFFICIAL_WORKFLOW_ARTIFACT_READER_PATH" | sed -n '1p')
if [[ ! "$official_workflow_artifact_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Official Workflow artifact reader on main."
fi
if ! git merge-base --is-ancestor "$official_workflow_artifact_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates manifest-free Official Workflow artifacts: ${official_workflow_artifact_reader_commit}."
fi
if ! git merge-base --is-ancestor "$wechat_workflows_only_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the WeChat Workflows-only receiver: ${wechat_workflows_only_commit}."
fi

if ! git merge-base --is-ancestor "$LINK_WALLET_GRANT_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Link wallet grant metadata writer: ${LINK_WALLET_GRANT_WRITER_COMMIT}."
fi

# G publishes native VNC bindings and always-present reference arrays. H's
# required readers must never reach a B-F API that can omit vncHosts. Resolve
# the producer's merged main commit, independently of the requested old target.
vnc_canonical_metadata_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$VNC_CANONICAL_METADATA_PATH" | sed -n '1p')
if [[ ! "$vnc_canonical_metadata_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged VNC canonical metadata producer on main."
fi
if ! git merge-base --is-ancestor "$vnc_canonical_metadata_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the VNC canonical metadata producer: ${vnc_canonical_metadata_commit}."
fi

# Native-only producers cannot roll back to Session-based handlers or deleters.
# The main-owned marker becomes authoritative when this cutover PR merges.
session_conversation_runtime_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SESSION_CONVERSATION_RUNTIME_PATH" | sed -n '1p')
if [ -n "$session_conversation_runtime_commit" ] && \
  ! git merge-base --is-ancestor "$session_conversation_runtime_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates native-only Session/Conversation retirement: ${session_conversation_runtime_commit}."
fi

if ! git merge-base --is-ancestor "$CHAT_THREAD_PROVENANCE_REMOVAL_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat thread provenance runtime removal: ${CHAT_THREAD_PROVENANCE_REMOVAL_COMMIT}."
fi

# The preparation clears retired host hashes without deleting devices or chat
# bindings. Only the session-only runtime mapping can overlap the later DROP;
# older APIs still name token_hash in implicit reads and writes.
computer_use_host_session_only_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$COMPUTER_USE_HOST_SESSION_ONLY_PATH" | sed -n '1p')
if [[ ! "$computer_use_host_session_only_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Computer Use session-only host mapping on main."
fi
if ! git merge-base --is-ancestor "$computer_use_host_session_only_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Computer Use session-only host mapping: ${computer_use_host_session_only_commit}."
fi

# #38737 removed the Native collection fence from every member SQL projection.
# Earlier APIs still include it in implicit INSERT, SELECT and RETURNING.
native_brief_member_runtime_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$NATIVE_BRIEF_MEMBER_RUNTIME_PATH" | sed -n '1p')
if [[ ! "$native_brief_member_runtime_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Native Morning Brief member runtime preparation on main."
fi
if ! git merge-base --is-ancestor "$native_brief_member_runtime_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Native Morning Brief member runtime preparation: ${native_brief_member_runtime_commit}."
fi

# #39325 omits Session storage_mounts from all runtime and root-schema SQL.
# Resolve that shipped preparation, not the later DROP, so compatible release-1
# APIs remain eligible after the physical contraction under #39310.
session_storage_mount_runtime_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SESSION_STORAGE_MOUNT_RUNTIME_PATH" | sed -n '1p')
if [[ ! "$session_storage_mount_runtime_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Session storage-mount runtime preparation on main."
fi
if ! git merge-base --is-ancestor "$session_storage_mount_runtime_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Session storage-mount runtime preparation: ${session_storage_mount_runtime_commit}."
fi

# Removing the shared Private-name index allows ordinary and Official rows with
# the same name. Earlier APIs resolve both by name and can recover an Official
# installation through the ordinary row. Keep already-deployed preparation
# releases eligible rather than requiring the later index-drop release.
workflow_name_scopes_preparation_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$WORKFLOW_NAME_SCOPES_PREPARATION_PATH" | sed -n '1p')
if [[ ! "$workflow_name_scopes_preparation_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Workflow namespace preparation on main."
fi
if ! git merge-base --is-ancestor "$workflow_name_scopes_preparation_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Workflow namespace preparation: ${workflow_name_scopes_preparation_commit}."
fi

# The draft contraction requires every draft row to carry its owner and a
# document. Only APIs with the child-only draft writer satisfy that.
if ! git merge-base --is-ancestor "$CHAT_THREAD_DRAFT_CHILD_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat thread draft child-only writer: ${CHAT_THREAD_DRAFT_CHILD_WRITER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$CHAT_THREAD_DRAFT_OWNER_KEY_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat thread draft owner key writer: ${CHAT_THREAD_DRAFT_OWNER_KEY_COMMIT}."
fi
if ! git merge-base --is-ancestor "$COMPUTER_USE_AUDIT_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the computer-use audit approval column cutover: ${COMPUTER_USE_AUDIT_WRITER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$CHAT_SEARCH_GIN_MAINTENANCE_REMOVAL_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat search GIN maintenance removal: ${CHAT_SEARCH_GIN_MAINTENANCE_REMOVAL_COMMIT}."
fi
if ! git merge-base --is-ancestor "$ADVISORY_LOCK_PREPARATION_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the advisory lock replacement protocols: ${ADVISORY_LOCK_PREPARATION_COMMIT}."
fi
if ! git merge-base --is-ancestor "$QUEUED_RUN_PROMOTION_REMOVAL_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the queued run promotion removal: ${QUEUED_RUN_PROMOTION_REMOVAL_COMMIT}."
fi
if ! git merge-base --is-ancestor "$UNIFIED_CHAT_QUEUE_RELEASE_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the unified chat queue release: ${UNIFIED_CHAT_QUEUE_RELEASE_COMMIT}."
fi
if ! git merge-base --is-ancestor "$RUNNER_STEER_ENDPOINTS_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the runner steer endpoints: ${RUNNER_STEER_ENDPOINTS_COMMIT}."
fi
if ! git merge-base --is-ancestor "$VIDEO_GENERATION_RETIREMENT_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the video generation retirement: ${VIDEO_GENERATION_RETIREMENT_COMMIT}."
fi
if ! git merge-base --is-ancestor "$PI_OPENROUTER_VERSIONED_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the versioned Pi OpenRouter writer: ${PI_OPENROUTER_VERSIONED_WRITER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$MODEL_EXECUTION_CAPTURE_WRITER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the model execution capture writer: ${MODEL_EXECUTION_CAPTURE_WRITER_COMMIT}."
fi

# The preparatory catalog release stops writing/reading payload and removes it
# from the runtime ORM. Resolve its merged commit, not a branch SHA. Once new
# entries have NULL payload, payload-dependent APIs are no longer supported
# rollback targets; the later physical DROP requires this same floor.
connector_catalog_payload_independent_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CONNECTOR_CATALOG_PAYLOAD_INDEPENDENT_PATH" | sed -n '1p')
if [[ ! "$connector_catalog_payload_independent_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged connector catalog payload-independent API on main."
fi
if ! git merge-base --is-ancestor "$connector_catalog_payload_independent_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the connector catalog payload-independent API: ${connector_catalog_payload_independent_commit}."
fi

# Migration 1255 drops the remaining non-link public_brand columns and renames
# five persisted link-layout columns. Earlier APIs implicitly name the retired
# columns in INSERT/SELECT, so rollback below the canonical migration is unsafe.
public_brand_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$PUBLIC_BRAND_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$public_brand_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged public_brand retirement on main."
fi
if ! git merge-base --is-ancestor "$public_brand_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the public_brand retirement: ${public_brand_retirement_commit}."
fi

if ! git merge-base --is-ancestor "$CHAT_THREAD_SNAPSHOT_R2_ONLY_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the R2-only chat thread snapshot API: ${CHAT_THREAD_SNAPSHOT_R2_ONLY_COMMIT}."
fi

# Migration 1259 drops agent_runs.last_heartbeat_at. Earlier APIs still declare
# it, so every agent_runs insert, bare select and bare returning names it.
agent_run_heartbeat_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$AGENT_RUN_HEARTBEAT_DROP_PATH" | sed -n '1p')
if [[ ! "$agent_run_heartbeat_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged agent_runs heartbeat column drop on main."
fi
if ! git merge-base --is-ancestor "$agent_run_heartbeat_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the agent_runs heartbeat column drop: ${agent_run_heartbeat_drop_commit}."
fi

# Migration 1260 deletes the personal subscription secrets mirror. Earlier APIs
# read that mirror, so they treat every personal Claude/Codex subscription as
# unavailable and their legacy import paths diverge from the account store.
personal_subscription_account_only_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$PERSONAL_SUBSCRIPTION_ACCOUNT_ONLY_PATH" | sed -n '1p')
if [[ ! "$personal_subscription_account_only_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged personal subscription account-only migration on main."
fi
if ! git merge-base --is-ancestor "$personal_subscription_account_only_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the personal subscription account-only store: ${personal_subscription_account_only_commit}."
fi

# Once the snapshot JSONB column is dropped, earlier APIs still name it in
# compaction writes (and older ones read it). Resolve the squash-merged commit
# from the migration so no branch-only SHA can become a rollback floor.
snapshot_jsonb_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CHAT_THREAD_SNAPSHOT_JSONB_DROP_PATH" | sed -n '1p')
if [[ ! "$snapshot_jsonb_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged chat thread snapshot JSONB drop on main."
fi
if ! git merge-base --is-ancestor "$snapshot_jsonb_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat thread snapshot JSONB drop: ${snapshot_jsonb_drop_commit}."
fi

# Removing the Stripe Portal brand metadata makes pre-cutover APIs unable to
# find the existing configuration. Resolve the cutover from the canonical main
# commit, not a branch-only SHA, before selecting a rollback API artifact.
stripe_portal_purpose_only_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$STRIPE_PORTAL_PURPOSE_ONLY_PATH" | sed -n '1p')
if [[ ! "$stripe_portal_purpose_only_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Stripe Portal purpose-only cutover on main."
fi
if ! git merge-base --is-ancestor "$stripe_portal_purpose_only_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Stripe Portal purpose-only cutover: ${stripe_portal_purpose_only_commit}."
fi

# Earlier API artifacts reopen retired reward callbacks and invoice parsing.
stripe_only_rewards_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$STRIPE_ONLY_REWARDS_PATH" | sed -n '1p')
if [[ ! "$stripe_only_rewards_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Stripe-only external reward cutover on main."
fi
if ! git merge-base --is-ancestor "$stripe_only_rewards_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Stripe-only external reward cutover: ${stripe_only_rewards_commit}."
fi

# Header-free Chat Event clients stop sending X-Chat-Event-Schema-Version.
# Earlier APIs require it and answer every Chat Event read with 400, so an API
# rollback below the canonical main commit that retired it breaks chat sync.
chat_event_schema_header_retired_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CHAT_EVENT_SCHEMA_HEADER_RETIRED_PATH" | sed -n '1p')
if [[ ! "$chat_event_schema_header_retired_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Chat Event schema header retirement on main."
fi
if ! git merge-base --is-ancestor "$chat_event_schema_header_retired_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Chat Event schema header retirement: ${chat_event_schema_header_retired_commit}."
fi

# Migration 1274 drops chat_threads.reasoning_effort,
# org_members_metadata.voice_input_model and
# morning_brief_native_occurrences.collection_facts. Earlier APIs still declare
# them, so every insert, bare select and bare returning on those tables names
# the dropped columns.
retired_preference_columns_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$RETIRED_PREFERENCE_COLUMNS_DROP_PATH" | sed -n '1p')
if [[ ! "$retired_preference_columns_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged retired preference column drop on main."
fi
if ! git merge-base --is-ancestor "$retired_preference_columns_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired preference column drop: ${retired_preference_columns_drop_commit}."
fi

# Migration 1283 drops selected_video_model from chat_threads,
# org_members_metadata, agent_runs and chat_thread_events and removes the
# video_model_updated event kind. Earlier APIs still declare the columns, so
# every insert, bare select and bare returning on those tables names them. This
# floor also covers #37256, the first API that stopped reading the columns.
video_model_columns_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$VIDEO_MODEL_COLUMNS_DROP_PATH" | sed -n '1p')
if [[ ! "$video_model_columns_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged video model column drop on main."
fi
if ! git merge-base --is-ancestor "$video_model_columns_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the video model column drop: ${video_model_columns_drop_commit}."
fi

# Migration 1287 drops selected_image_model from chat_threads and
# chat_thread_events and removes the image_model_updated event kind. Earlier
# APIs still declare the columns, so every insert, bare select and bare
# returning on those tables names them, and their raw thread-event insert names
# selected_image_model explicitly.
image_model_thread_columns_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$IMAGE_MODEL_THREAD_COLUMNS_DROP_PATH" | sed -n '1p')
if [[ ! "$image_model_thread_columns_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged image model thread column drop on main."
fi
if ! git merge-base --is-ancestor "$image_model_thread_columns_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the image model thread column drop: ${image_model_thread_columns_drop_commit}."
fi

# Migration 1315 drops the retired video entitlement. Earlier APIs still name
# it in entitlement reads/writes, model bootstrap and reward wallet creation.
video_entitlement_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$VIDEO_ENTITLEMENT_DROP_PATH" | sed -n '1p')
if [[ ! "$video_entitlement_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged video entitlement column drop on main."
fi
if ! git merge-base --is-ancestor "$video_entitlement_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the video entitlement column drop: ${video_entitlement_drop_commit}."
fi

# Migration 1330 drops agents.model_provider_id, agents.selected_model,
# agents.prefer_personal_provider, model_providers.secret_id and
# org_plan_entitlements.support_byok. Every earlier API still declares them, so
# agent and entitlement reads and writes name the dropped columns. This floor
# descends from, and so supersedes, the earlier run model schema contraction.
retired_model_configuration_columns_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$RETIRED_MODEL_CONFIGURATION_COLUMNS_DROP_PATH" | sed -n '1p')
if [[ ! "$retired_model_configuration_columns_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged retired model configuration column drop on main."
fi
if ! git merge-base --is-ancestor "$retired_model_configuration_columns_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired model configuration column drop: ${retired_model_configuration_columns_drop_commit}."
fi

# Migration 1332 drops the legacy chat_threads provider pin columns
# (model_provider_id, model_provider_type, model_provider_credential_scope).
# Every earlier API still declares them, so its chat thread inserts and bare
# selects name the dropped columns.
chat_thread_provider_pin_columns_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CHAT_THREAD_PROVIDER_PIN_COLUMNS_DROP_PATH" | sed -n '1p')
if [[ ! "$chat_thread_provider_pin_columns_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged chat thread provider pin column drop on main."
fi
if ! git merge-base --is-ancestor "$chat_thread_provider_pin_columns_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat thread provider pin column drop: ${chat_thread_provider_pin_columns_drop_commit}."
fi
# Migration 1333 drops model_providers.auth_method, model_providers.is_default,
# model_providers.selected_model, model_routes.price_tier and
# run_model_catalog.is_system_default. Every earlier API still declares and
# selects them in personal subscription and model catalog reads, so it cannot
# serve after 1333. This floor descends from the 1332 floor.
dead_model_provider_columns_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$DEAD_MODEL_PROVIDER_COLUMNS_DROP_PATH" | sed -n '1p')
if [[ ! "$dead_model_provider_columns_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged dead model provider column drop on main."
fi
if ! git merge-base --is-ancestor "$dead_model_provider_columns_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the dead model provider column drop: ${dead_model_provider_columns_drop_commit}."
fi

# Migration 1334 is the connector catalog Release 2 contraction. It drops the
# legacy catalog sync state, active snapshot, compatibility evaluation and
# runtime projection tables plus the redundant pointer and entry columns. Every
# earlier API still writes them from its catalog synchronizer and preview seed,
# and APIs before Release 1 (#37861) also read them in business paths, so no
# earlier API can serve after 1334. This floor descends from the 1333 floor.
connector_catalog_release_2_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CONNECTOR_CATALOG_RELEASE_2_PATH" | sed -n '1p')
if [[ ! "$connector_catalog_release_2_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged connector catalog Release 2 contraction on main."
fi
if ! git merge-base --is-ancestor "$connector_catalog_release_2_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the connector catalog Release 2 contraction: ${connector_catalog_release_2_commit}."
fi

# Migration 1338 drops built_in_model_candidate_cooldown, the frozen OAuth
# copies on model_providers and model_provider_auth_sessions.sandbox_id, and
# tightens the service tier and Pi route class checks. Every earlier API reads
# the cooldown table while resolving the Auto route and selects every column of
# both provider tables, so it cannot serve after 1338. This floor descends from
# the 1334 floor.
model_route_state_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$MODEL_ROUTE_STATE_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$model_route_state_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged model route state retirement on main."
fi
if ! git merge-base --is-ancestor "$model_route_state_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the model route state retirement: ${model_route_state_retirement_commit}."
fi

# Migration 1343 drops the Pi stable-context heads, artifacts, artifact
# resources and resource snapshot tables, and renames the generation and
# publication tables to storage_publication_generations/tokens. Every earlier
# API writes the old tables on Agent instructions, Workflow and Storage
# publication paths, so it cannot serve after 1343. This floor descends from
# the 1338 floor.
pi_stable_context_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$PI_STABLE_CONTEXT_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$pi_stable_context_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Pi stable-context retirement on main."
fi
if ! git merge-base --is-ancestor "$pi_stable_context_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Pi stable-context retirement: ${pi_stable_context_retirement_commit}."
fi

# Earlier APIs name the retired per-run trace column in launch, detail and
# completion queries (including implicit Drizzle projections).
pi_debug_trace_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$PI_DEBUG_TRACE_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$pi_debug_trace_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Pi debug trace retirement on main."
fi
if ! git merge-base --is-ancestor "$pi_debug_trace_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Pi debug trace retirement: ${pi_debug_trace_retirement_commit}."
fi

# Migration 1356 drops Allowance history and its hourly columns. Earlier APIs
# still read the allocation table and write the retired hourly shape, so none
# can serve after the contraction. Resolve the canonical first-parent main
# commit, never a branch-only implementation SHA.
usage_allowance_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$USAGE_ALLOWANCE_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$usage_allowance_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Usage Allowance retirement on main."
fi
if ! git merge-base --is-ancestor "$usage_allowance_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Usage Allowance retirement: ${usage_allowance_retirement_commit}."
fi

# Prepared SSH writers no longer mirror needs_rebind. APIs before the canonical
# transport migration infer authority from that flag and can misread retained
# private bindings, even while its physical column remains for outgoing SQL.
ssh_canonical_transport_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SSH_CANONICAL_TRANSPORT_PATH" | sed -n '1p')
if [[ ! "$ssh_canonical_transport_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged canonical SSH transport on main."
fi
if ! git merge-base --is-ancestor "$ssh_canonical_transport_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates canonical SSH transport: ${ssh_canonical_transport_commit}."
fi

# Release 2 of #39378 stops writing official_result_email_enabled (new Official
# Automations store NULL) and publishes catalog schema v3. Earlier APIs treat
# NULL as incomplete dormant materialization state or mismatched ownership and
# predate the v3 writer, so no earlier API is a safe rollback target.
official_result_email_runtime_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$OFFICIAL_RESULT_EMAIL_RUNTIME_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$official_result_email_runtime_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Official result-email runtime retirement on main."
fi
if ! git merge-base --is-ancestor "$official_result_email_runtime_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Official result-email runtime retirement: ${official_result_email_runtime_retirement_commit}."
fi

# Release 3 of #39378 drops official_automation_result_email_claims,
# workflow_automations.official_result_email_enabled and the email_outbox source
# pair. Release-1 APIs name that storage in their completion-email producer and
# ORM, and release-2 APIs (including 1.729.1) in their bounded legacy consumer
# (#39524), so no earlier API can serve after the contraction. This floor
# descends from, and so supersedes, that consumer's floor. Resolve the canonical
# first-parent main commit, never a branch-only SHA.
official_result_email_storage_contraction_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$OFFICIAL_RESULT_EMAIL_STORAGE_CONTRACTION_PATH" | sed -n '1p')
if [[ ! "$official_result_email_storage_contraction_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Official result-email storage contraction on main."
fi
if ! git merge-base --is-ancestor "$official_result_email_storage_contraction_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Official result-email storage contraction: ${official_result_email_storage_contraction_commit}."
fi

# Older APIs read the catalog and write identities for built-in schedules.
official_storage_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$OFFICIAL_WORKFLOW_STORAGE_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$official_storage_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Official Workflow storage retirement on main."
fi
if ! git merge-base --is-ancestor "$official_storage_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Official Workflow storage retirement: ${official_storage_retirement_commit}."
fi

# Migration 1658 drops 9 retired artifact/sharing tables, renames
# artifact_user_shares to artifact_shares, and drops 3 redundant columns on
# artifacts. Earlier APIs still query artifact_user_shares (and pre-Release-2
# builds reference the dropped tables), so no earlier API can serve after 1658.
artifact_storage_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$ARTIFACT_STORAGE_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$artifact_storage_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Artifact storage retirement on main."
fi
if ! git merge-base --is-ancestor "$artifact_storage_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Artifact storage retirement: ${artifact_storage_retirement_commit}."
fi

# The 1660 release removed the cron and staff route that read the dropped table.
workflow_backfill_runtime_retirement_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$WORKFLOW_BACKFILL_RUNTIME_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$workflow_backfill_runtime_retirement_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Workflow backfill runtime retirement on main."
fi
if ! git merge-base --is-ancestor "$workflow_backfill_runtime_retirement_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Workflow backfill runtime retirement: ${workflow_backfill_runtime_retirement_commit}."
fi

# The 1677 release removed every claimed_workflow_attachments statement, which a
# later migration drops. Earlier APIs delete from it in every Run completion.
claimed_workflow_attachment_removal_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CLAIMED_WORKFLOW_ATTACHMENT_REMOVAL_PATH" | sed -n '1p')
if [[ ! "$claimed_workflow_attachment_removal_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged claimed Workflow attachment removal on main."
fi
if ! git merge-base --is-ancestor "$claimed_workflow_attachment_removal_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the claimed Workflow attachment removal: ${claimed_workflow_attachment_removal_commit}."
fi

# Memory version retention deletes the objects of fenced versions. Earlier APIs
# ignore the 1688 fence and can publish a retiring version whose objects are gone.
memory_version_retirement_fence_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$MEMORY_VERSION_RETIREMENT_FENCE_PATH" | sed -n '1p')
if [[ ! "$memory_version_retirement_fence_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Memory version retirement fence on main."
fi
if ! git merge-base --is-ancestor "$memory_version_retirement_fence_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Memory version retirement fence: ${memory_version_retirement_fence_commit}."
fi

# The first API release with archive readers only prepares storage. Physical
# retirement requires a second distinct verified API release and a drained writer.
proactive_history_reader=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- turbo/packages/db/src/migrations/1653_archive_proactive_workflow_history.sql | sed -n '1p')
if [[ ! "$proactive_history_reader" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the proactive history reader on main."
fi
proactive_reader_releases=$(git for-each-ref --contains="$proactive_history_reader" --merged=origin/main \
  --format='%(objectname) %(*objectname)' 'refs/tags/api-v*' \
  | awk '{ commits[($2 ? $2 : $1)] = 1 } END { print length(commits) }')
if (( proactive_reader_releases >= 2 )) && ! git merge-base --is-ancestor "$proactive_history_reader" "$TARGET_COMMIT"; then
  fail "Rollback target predates archived proactive workflow history: ${proactive_history_reader}."
fi

# Physical needs_rebind contraction requires the independently released runtime
# preparation. Earlier canonical APIs still name it in implicit ORM statements.
ssh_needs_rebind_independent_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SSH_NEEDS_REBIND_INDEPENDENT_PATH" | sed -n '1p')
if [[ ! "$ssh_needs_rebind_independent_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged needs_rebind-independent SSH preparation on main."
fi
if ! git merge-base --is-ancestor "$ssh_needs_rebind_independent_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the needs_rebind-independent SSH preparation: ${ssh_needs_rebind_independent_commit}."
fi

# Chat Event V8 removes eight event types and two context types. Earlier APIs
# serve V7 rows and snapshots that V8 App builds reject, so no earlier API can
# serve chat reads.
chat_event_v8_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CHAT_EVENT_V8_PATH" | sed -n '1p')
if [[ ! "$chat_event_v8_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Chat Event V8 migration on main."
fi
if ! git merge-base --is-ancestor "$chat_event_v8_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Chat Event V8 migration: ${chat_event_v8_commit}."
fi

# Browser viewer mutations send an empty body. APIs predating this contract
# still require a request event ID, so they cannot serve the current App.
browser_session_mutations_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$BROWSER_SESSION_MUTATIONS_PATH" | sed -n '1p')
if [[ ! "$browser_session_mutations_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Browser session mutation contract on main."
fi
if ! git merge-base --is-ancestor "$browser_session_mutations_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Browser session mutation contract: ${browser_session_mutations_commit}."
fi

# Paired rollback can promote the API before all outgoing Runners exit.
run_webhook_paths_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$RUN_WEBHOOK_PATHS_PATH" | sed -n '1p')
if [[ ! "$run_webhook_paths_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Run webhook paths on main."
fi
if ! git merge-base --is-ancestor "$run_webhook_paths_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Run webhook paths: ${run_webhook_paths_commit}."
fi

# Host Worker aliases resolve through the API even while URL editing is disabled.
# Earlier APIs cannot authorize a renamed site or preserve it on publication.
hosted_site_url_routing_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$HOSTED_SITE_URL_ROUTING_PATH" | sed -n '1p')
if [[ ! "$hosted_site_url_routing_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged hosted-site URL routing contract on main."
fi
if ! git merge-base --is-ancestor "$hosted_site_url_routing_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the hosted-site URL routing contract: ${hosted_site_url_routing_commit}."
fi

# Installed Native Desktop versions use Ably wakeups and heartbeat hints rather
# than periodic claims. Earlier APIs cannot authorize or recover that protocol.
computer_use_command_notifications_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$COMPUTER_USE_COMMAND_NOTIFICATIONS_PATH" | sed -n '1p')
if [[ ! "$computer_use_command_notifications_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Computer Use command notification contract on main."
fi
if ! git merge-base --is-ancestor "$computer_use_command_notifications_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Computer Use command notification contract: ${computer_use_command_notifications_commit}."
fi

# Bridge-free Native ZIPs are safe only while dormant Squirrel clients receive
# the retained migration hop. Earlier APIs would restore mutable latest selection.
# Resolve the merged preparation, never this bridge-removal branch's SHA.
desktop_migration_hop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$DESKTOP_MIGRATION_HOP_PATH" | sed -n '1p')
if [[ ! "$desktop_migration_hop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Desktop migration-hop policy on main."
fi
if ! git merge-base --is-ancestor "$desktop_migration_hop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the frozen Desktop migration-hop policy: ${desktop_migration_hop_commit}."
fi

# Migration 1282 drops the retired integration agent preference and
# self-hosted Telegram tables, feishu_org_installations.default_agent_id,
# telegram_chat_thread_routes.telegram_user_link_id and
# telegram_messages.installation_id. Earlier APIs still declare those columns,
# so their Telegram message and route inserts name the dropped columns.
retired_integration_agent_tables_drop_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$RETIRED_INTEGRATION_AGENT_TABLES_DROP_PATH" | sed -n '1p')
if [[ ! "$retired_integration_agent_tables_drop_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged retired integration agent table drop on main."
fi
if ! git merge-base --is-ancestor "$retired_integration_agent_tables_drop_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired integration agent table drop: ${retired_integration_agent_tables_drop_commit}."
fi

# #41333 deployed the canonical Storage-output log reader before duplicate
# artifact writes stopped. Read its explicit floor from current main so that
# the shipped preparation remains eligible, independently of this cleanup.
if ! run_storage_output_reader_commit=$(git show "origin/main:${RUN_STORAGE_OUTPUT_READER_PATH}"); then
  fail "Cannot read the Run Storage-output reader rollback floor from main."
fi
if [[ ! "$run_storage_output_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Run Storage-output reader rollback floor."
fi
if ! git merge-base --is-ancestor "$run_storage_output_reader_commit" origin/main; then
  fail "Run Storage-output reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$run_storage_output_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Run Storage-output log reader: ${run_storage_output_reader_commit}."
fi

# #41656 prepared the API for Guest completion.storageOutputs before its writer
# switched. Draining Guests can outlive a Runner rollback, so the API target must
# retain that reader independently of the selected Runner artifact.
if ! guest_storage_output_completion_reader_commit=$(git show "origin/main:${GUEST_STORAGE_OUTPUT_COMPLETION_READER_PATH}"); then
  fail "Cannot read the Guest Storage-output completion reader rollback floor from main."
fi
if [[ ! "$guest_storage_output_completion_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Guest Storage-output completion reader rollback floor."
fi
if ! git merge-base --is-ancestor "$guest_storage_output_completion_reader_commit" origin/main; then
  fail "Guest Storage-output completion reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$guest_storage_output_completion_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Guest Storage-output completion reader: ${guest_storage_output_completion_reader_commit}."
fi

# The cleanup and raised App floor form one compatibility boundary. A prepared
# reader alone is insufficient: an earlier API would restore its lower App floor
# and re-admit pages requiring aliases absent from canonical-only snapshots.
storage_debug_contracts_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$STORAGE_DEBUG_CONTRACTS_PATH" | sed -n '1p')
if [[ ! "$storage_debug_contracts_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Storage debug contract cleanup on main."
fi
if ! git merge-base --is-ancestor "$storage_debug_contracts_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Storage debug contract cleanup: ${storage_debug_contracts_commit}."
fi

# Canonical Project parts now use ordinary chat/draft contracts. Earlier APIs
# reject those writes and restore reader floors below the prepared clients.
project_wire_contracts_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$PROJECT_WIRE_CONTRACTS_PATH" | sed -n '1p')
if [[ ! "$project_wire_contracts_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Project wire contract activation on main."
fi
if ! git merge-base --is-ancestor "$project_wire_contracts_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Project wire contract activation: ${project_wire_contracts_commit}."
fi

# The v2 CLI needs the prepared non-Run reader and writer. Keep the application
# mapping that omits the discriminator eligible for the later DB contraction.
teams_identity_preparation_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$TEAMS_IDENTITY_PREPARATION_PATH" | sed -n '1p')
if [[ ! "$teams_identity_preparation_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Teams identity preparation on main."
fi
if ! git merge-base --is-ancestor "$teams_identity_preparation_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Teams identity preparation: ${teams_identity_preparation_commit}."
fi

# Pi memory's private tables no longer exist. Earlier APIs still name them
# during ordinary native memory writes, even though producers were retired.
pi_memory_retired_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$PI_MEMORY_RETIRED_PATH" | sed -n '1p')
if [[ ! "$pi_memory_retired_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Pi memory storage retirement on main."
fi
if ! git merge-base --is-ancestor "$pi_memory_retired_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Pi memory storage retirement: ${pi_memory_retired_commit}."
fi

# #47016 stops Custom/Atom issuance before the Custom read contract is removed.
# A rollback must not restore writers that can recreate the retired plan.
if ! retired_billing_issuance_commit=$(git show "origin/main:${RETIRED_BILLING_ISSUANCE_PATH}"); then
  fail "Cannot read the retired billing issuance rollback floor from main."
fi
if [[ ! "$retired_billing_issuance_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid retired billing issuance rollback floor."
fi
if ! git merge-base --is-ancestor "$retired_billing_issuance_commit" origin/main; then
  fail "Retired billing issuance rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$retired_billing_issuance_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Custom/Atom issuance retirement: ${retired_billing_issuance_commit}."
fi

# #54685 stopped writing the Pi Codex subscription route; Runners from #54688
# Release 2 no longer read it. Runner and API rollbacks run concurrently, so an
# older API could hand that route to a Runner that rejects it.
if ! pi_codex_writer_retired_commit=$(git show "origin/main:${PI_CODEX_WRITER_RETIRED_PATH}"); then
  fail "Cannot read the Pi Codex writer retirement rollback floor from main."
fi
if [[ ! "$pi_codex_writer_retired_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Pi Codex writer retirement rollback floor."
fi
if ! git merge-base --is-ancestor "$pi_codex_writer_retired_commit" origin/main; then
  fail "Pi Codex writer retirement rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$pi_codex_writer_retired_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Pi Codex writer retirement: ${pi_codex_writer_retired_commit}."
fi

# #54730 removed the last reader of run_model_catalog.pi_route_class, and
# migration 1696 drops the column. Earlier APIs still select it, so they would
# fail against the contracted schema.
if ! pi_route_class_reader_retired_commit=$(git show "origin/main:${PI_ROUTE_CLASS_READER_RETIRED_PATH}"); then
  fail "Cannot read the Pi route class reader retirement rollback floor from main."
fi
if [[ ! "$pi_route_class_reader_retired_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Pi route class reader retirement rollback floor."
fi
if ! git merge-base --is-ancestor "$pi_route_class_reader_retired_commit" origin/main; then
  fail "Pi route class reader retirement rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$pi_route_class_reader_retired_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Pi route class reader retirement: ${pi_route_class_reader_retired_commit}."
fi

# #54776 (#54791) removed all legacy /api/me/subscriptions/antigravity readers
# and writers of antigravity_member_profiles, and migration 1703 drops the
# table. Earlier APIs still query it, so they would fail against the contracted
# schema.
if ! antigravity_member_profiles_floor=$(git show "origin/main:${ANTIGRAVITY_MEMBER_PROFILES_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the Antigravity member profiles rollback floor from main."
fi
if [[ ! "$antigravity_member_profiles_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Antigravity member profiles rollback floor."
fi
if ! git merge-base --is-ancestor "$antigravity_member_profiles_floor" origin/main; then
  fail "Antigravity member profiles rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$antigravity_member_profiles_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Antigravity member profiles retirement: ${antigravity_member_profiles_floor}."
fi

# #54817 removed every runtime and SQL-function dependency on
# org_plan_entitlements.member_invitation_lifetime_limit and
# users.free_member_invitation_attempts. Earlier APIs still name them in writes.
if ! invitation_attempt_storage_floor=$(git show "origin/main:${INVITATION_ATTEMPT_STORAGE_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the invitation-attempt storage rollback floor from main."
fi
if [[ ! "$invitation_attempt_storage_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid invitation-attempt storage rollback floor."
fi
if ! git merge-base --is-ancestor "$invitation_attempt_storage_floor" origin/main; then
  fail "Invitation-attempt storage rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$invitation_attempt_storage_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the invitation-attempt storage retirement: ${invitation_attempt_storage_floor}."
fi

# #54752 and #54862 removed every reader/writer of run_built_in_admissions,
# start_run_built_in_admission, and the four retired agent_runs columns
# (summary, model_long_context_min_total_input_tokens, reasoning_effort,
# codex_service_tier). Earlier APIs still name them.
if ! run_built_in_admissions_floor=$(git show "origin/main:${RUN_BUILT_IN_ADMISSIONS_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the Run built-in admissions rollback floor from main."
fi
if [[ ! "$run_built_in_admissions_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Run built-in admissions rollback floor."
fi
if ! git merge-base --is-ancestor "$run_built_in_admissions_floor" origin/main; then
  fail "Run built-in admissions rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$run_built_in_admissions_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Run built-in admissions retirement: ${run_built_in_admissions_floor}."
fi

# #54984 (Chat Event V9 Release 2) strictly supersedes Release 1 (#54953) and
# reads/writes V9 chat event snapshots. Migration 1725 retires all V8 snapshot
# pointers and tightens chat_event_snapshots.archive_schema_version to = 9, so
# earlier V8 APIs cannot read snapshots or publish new ones.
if ! chat_event_v9_release_2_floor=$(git show "origin/main:${CHAT_EVENT_V9_RELEASE_2_API_PATH}"); then
  fail "Cannot read the Chat Event V9 Release 2 rollback floor from main."
fi
if [[ ! "$chat_event_v9_release_2_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Chat Event V9 Release 2 rollback floor."
fi
if ! git merge-base --is-ancestor "$chat_event_v9_release_2_floor" origin/main; then
  fail "Chat Event V9 Release 2 rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$chat_event_v9_release_2_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates Chat Event V9 Release 2: ${chat_event_v9_release_2_floor}."
fi

# #54945 reverted iOS Live Activities and removed every reader and writer of
# ios_live_activities. Earlier APIs still query and write the dropped table.
if ! ios_live_activities_floor=$(git show "origin/main:${IOS_LIVE_ACTIVITIES_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the iOS Live Activities rollback floor from main."
fi
if [[ ! "$ios_live_activities_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid iOS Live Activities rollback floor."
fi
if ! git merge-base --is-ancestor "$ios_live_activities_floor" origin/main; then
  fail "iOS Live Activities rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$ios_live_activities_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the iOS Live Activities retirement: ${ios_live_activities_floor}."
fi

# #55164 stopped reading and writing org_members_metadata.cloud_browser_enabled_by_default.
# Earlier APIs still name that dropped column in SQL.
if ! chat_thread_remote_toggles_floor=$(git show "origin/main:${CHAT_THREAD_REMOTE_TOGGLES_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the chat-thread remote toggles rollback floor from main."
fi
if [[ ! "$chat_thread_remote_toggles_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid chat-thread remote toggles rollback floor."
fi
if ! git merge-base --is-ancestor "$chat_thread_remote_toggles_floor" origin/main; then
  fail "Chat-thread remote toggles rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$chat_thread_remote_toggles_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat-thread remote toggles retirement: ${chat_thread_remote_toggles_floor}."
fi

# #55354 removed all remaining SQL writers of chat_thread_events.{computer_use_host_id,
# cloud_browser_enabled} and omitted chat_threads.{cloud_browser_enabled,
# workspace_connection_id, workspace_path} from runtime/chat-thread.ts. Earlier
# APIs still name those dropped columns in SQL.
if ! chat_thread_legacy_columns_floor=$(git show "origin/main:${CHAT_THREAD_LEGACY_COLUMNS_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the chat-thread legacy columns rollback floor from main."
fi
if [[ ! "$chat_thread_legacy_columns_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid chat-thread legacy columns rollback floor."
fi
if ! git merge-base --is-ancestor "$chat_thread_legacy_columns_floor" origin/main; then
  fail "Chat-thread legacy columns rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$chat_thread_legacy_columns_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat-thread legacy columns retirement: ${chat_thread_legacy_columns_floor}."
fi

# #57068 drops chat_threads.{framework, framework_session_id,
# framework_session_run_id}, sends storage-only Guest completions and stops
# rewriting framework Memory paths in Runner. #57102 accepts that completion,
# writes the shared Memory path and names none of those columns. Its Runner
# version also postdates #56988, which no longer needs the fallback envelope.
if ! chat_thread_framework_session_floor=$(git show "origin/main:${CHAT_THREAD_FRAMEWORK_SESSION_RETIRED_API_PATH}"); then
  fail "Cannot read the chat-thread framework session rollback floor from main."
fi
if [[ ! "$chat_thread_framework_session_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid chat-thread framework session rollback floor."
fi
if ! git merge-base --is-ancestor "$chat_thread_framework_session_floor" origin/main; then
  fail "Chat-thread framework session rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$chat_thread_framework_session_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the chat-thread framework session retirement: ${chat_thread_framework_session_floor}."
fi

# #55487 stopped all SQL reads and writes of billing_run_attribution,
# usage_event.{billing_run_id, billing_anchor_at, billing_context}, and
# usage_event_hourly_rollup.{run_id, billing_run_id, billing_anchor_at,
# billing_context}. Earlier APIs still name those dropped objects in SQL.
if ! billing_ledger_agent_runs_floor=$(git show "origin/main:${BILLING_LEDGER_AGENT_RUNS_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the billing-ledger agent_runs-independent rollback floor from main."
fi
if [[ ! "$billing_ledger_agent_runs_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid billing-ledger agent_runs-independent rollback floor."
fi
if ! git merge-base --is-ancestor "$billing_ledger_agent_runs_floor" origin/main; then
  fail "Billing-ledger agent_runs-independent rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$billing_ledger_agent_runs_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the billing-ledger agent_runs decoupling: ${billing_ledger_agent_runs_floor}."
fi

# PR1 introduced /api/connectors/connected and /api/remotes/overview before
# App consumers switched. A rollback must retain those resource endpoints even
# when the selected API predates the later legacy overview removal.
if ! connector_resource_split_commit=$(git show "origin/main:${CONNECTOR_RESOURCE_SPLIT_PATH}"); then
  fail "Cannot read the Connector resource split rollback floor from main."
fi
if [[ ! "$connector_resource_split_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Connector resource split rollback floor."
fi
if ! git merge-base --is-ancestor "$connector_resource_split_commit" origin/main; then
  fail "Connector resource split rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$connector_resource_split_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Connector resource split: ${connector_resource_split_commit}."
fi

# Once v2 OAuth credentials are written, an older API cannot execute them.
vercel_oauth_v2_api_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$VERCEL_OAUTH_V2_API_PATH" | sed -n '1p')
if [[ ! "$vercel_oauth_v2_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Vercel OAuth v2 API rollback floor on main."
fi
if ! git merge-base --is-ancestor "$vercel_oauth_v2_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Vercel OAuth v2 support: ${vercel_oauth_v2_api_commit}."
fi

# Turning off remediation stops new user grants. Existing grants still need
# their issuing client for refresh and must stay isolated from Gmail MCP.
gmail_oauth_client_api_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$GMAIL_OAUTH_CLIENT_API_PATH" | sed -n '1p')
if [[ ! "$gmail_oauth_client_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the Gmail OAuth client API rollback floor on main."
fi
if ! git merge-base --is-ancestor "$gmail_oauth_client_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Gmail OAuth client binding: ${gmail_oauth_client_api_commit}."
fi

# A member can still refresh a user-client Drive connection after the switch is off.
drive_oauth_client_api_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$DRIVE_OAUTH_CLIENT_API_PATH" | sed -n '1p')
if [[ ! "$drive_oauth_client_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the Drive OAuth client API rollback floor on main."
fi
if ! git merge-base --is-ancestor "$drive_oauth_client_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Drive OAuth client binding: ${drive_oauth_client_api_commit}."
fi

# Current CLI diagnostics require canonical targets for environment and URL
# responses. Older APIs cannot serve that reader after an independent rollback.
if ! connector_diagnostic_targets_commit=$(git show "origin/main:${CONNECTOR_DIAGNOSTIC_TARGETS_PATH}"); then
  fail "Cannot read the Connector diagnostic targets rollback floor from main."
fi
if [[ ! "$connector_diagnostic_targets_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Connector diagnostic targets rollback floor."
fi
if ! git merge-base --is-ancestor "$connector_diagnostic_targets_commit" origin/main; then
  fail "Connector diagnostic targets rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$connector_diagnostic_targets_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates canonical Connector diagnostic targets: ${connector_diagnostic_targets_commit}."
fi

if ! git merge-base --is-ancestor "$AGENT_INSTRUCTIONS_DB_ONLY_READER_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates the database-only Agent instructions reader: ${AGENT_INSTRUCTIONS_DB_ONLY_READER_COMMIT}."
fi

# Hash-only Runners cannot execute claims from an inline/document API producer.
# Read the activation floor from current main, independently of the Runner reader floor.
if ! content_bundle_reference_only_api_commit=$(git show "origin/main:${CONTENT_BUNDLE_REFERENCE_ONLY_API_PATH}"); then
  fail "Cannot read the reference-only content bundle API rollback floor from main."
fi
if [[ ! "$content_bundle_reference_only_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid reference-only content bundle API rollback floor."
fi
if ! git merge-base --is-ancestor "$content_bundle_reference_only_api_commit" origin/main; then
  fail "Reference-only content bundle API rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$content_bundle_reference_only_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates reference-only content bundle claims: ${content_bundle_reference_only_api_commit}."
fi

# Bundle-only Seed updates do not create matching legacy Storage versions.
# Earlier sync publishers still require those versions when content is unchanged.
seed_skill_bundle_only_api_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SEED_SKILL_BUNDLE_ONLY_API_PATH" | sed -n '1p')
if [[ ! "$seed_skill_bundle_only_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Seed Skill bundle-only publisher on main."
fi
if ! git merge-base --is-ancestor "$seed_skill_bundle_only_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Seed Skill bundle-only publisher: ${seed_skill_bundle_only_api_commit}."
fi

# Earlier APIs query built_in_skills during run startup and publish to it from cron.
if ! built_in_skill_catalog_api_commit=$(git show "origin/main:${BUILT_IN_SKILL_CATALOG_API_PATH}"); then
  fail "Cannot read the built-in Skill catalog API rollback floor from main."
fi
if [[ ! "$built_in_skill_catalog_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid built-in Skill catalog API rollback floor."
fi
if ! git merge-base --is-ancestor "$built_in_skill_catalog_api_commit" origin/main; then
  fail "Built-in Skill catalog API rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$built_in_skill_catalog_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates removal of built-in Skill catalog access: ${built_in_skill_catalog_api_commit}."
fi

# Captured Connector bundles must retain Workflow precedence, even after the
# rollout switch is disabled. Earlier claim readers emit duplicate mount paths.
connector_skill_bundle_claims_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CONNECTOR_SKILL_BUNDLE_CLAIMS_PATH" | sed -n '1p')
if [[ ! "$connector_skill_bundle_claims_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Connector Skill bundle claim reader on main."
fi
if ! git merge-base --is-ancestor "$connector_skill_bundle_claims_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Connector Skill bundle claim precedence: ${connector_skill_bundle_claims_commit}."
fi

# The marker records the separately deployed Runner reader. Its own addition
# is the API reader floor: both must accept captured single-character Skills.
if ! single_character_skill_runner_commit=$(git show "origin/main:${SINGLE_CHARACTER_SKILL_READER_PATH}"); then
  fail "Cannot read the single-character Skill Runner reader rollback floor from main."
fi
if [[ ! "$single_character_skill_runner_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid single-character Skill Runner reader rollback floor."
fi
if ! git merge-base --is-ancestor "$single_character_skill_runner_commit" origin/main; then
  fail "Single-character Skill Runner reader rollback floor is not on main."
fi
single_character_skill_api_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SINGLE_CHARACTER_SKILL_READER_PATH" | sed -n '1p')
if [[ ! "$single_character_skill_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged single-character Skill API reader on main."
fi
if ! git merge-base --is-ancestor "$single_character_skill_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the single-character Skill API reader: ${single_character_skill_api_commit}."
fi

# Current Runners omit the temporary claim query. Earlier APIs leave their
# single-character Skill jobs pending forever, even with a compatible Runner.
single_character_skill_capability_free_api_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SINGLE_CHARACTER_SKILL_CAPABILITY_FREE_API_PATH" | sed -n '1p')
if [[ ! "$single_character_skill_capability_free_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged capability-free single-character Skill API on main."
fi
if ! git merge-base --is-ancestor "$single_character_skill_capability_free_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates capability-free single-character Skill claims: ${single_character_skill_capability_free_api_commit}."
fi

if ! git merge-base --is-ancestor "$CONTENT_BUNDLE_PREPARATION_COMMIT" "$TARGET_COMMIT"; then
  fail "Rollback target predates immutable content bundle publication: ${CONTENT_BUNDLE_PREPARATION_COMMIT}."
fi

# Catalog v4 and provenance v2 survive rollback. The released source-only
# revision reader also tolerates the contracted legacy Storage-binding columns;
# its publisher fences against downgrading an accepted v4 catalog.
if ! official_workflow_bundle_reader_commit=$(git show "origin/main:${OFFICIAL_WORKFLOW_BUNDLE_READER_PATH}"); then
  fail "Cannot read the Official Workflow bundle reader rollback floor from main."
fi
if [[ ! "$official_workflow_bundle_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Official Workflow bundle reader rollback floor."
fi
if ! git merge-base --is-ancestor "$official_workflow_bundle_reader_commit" origin/main; then
  fail "Official Workflow bundle reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$official_workflow_bundle_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Official Workflow bundle reader preparation: ${official_workflow_bundle_reader_commit}."
fi

# Independent Registry publication no longer advances legacy Storage HEADs.
# Read the floor from current main before resolving any provider artifacts.
if ! registry_archive_reader_commit=$(git show "origin/main:${REGISTRY_ARCHIVE_READER_PATH}"); then
  fail "Cannot read the Registry archive reader rollback floor from main."
fi
if [[ ! "$registry_archive_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Registry archive reader rollback floor."
fi
if ! git merge-base --is-ancestor "$registry_archive_reader_commit" origin/main; then
  fail "Registry archive reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$registry_archive_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates independent Registry archive reads: ${registry_archive_reader_commit}."
fi

# The cleanup reader requires startupInputs, and the cleanup writer sends it alone.
if ! startup_inputs_commit=$(git show "origin/main:${STARTUP_INPUTS_PATH}"); then
  fail "Cannot read the startup inputs rollback floor from main."
fi
if [[ ! "$startup_inputs_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid startup inputs rollback floor."
fi
if ! git merge-base --is-ancestor "$startup_inputs_commit" origin/main; then
  fail "Startup inputs rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$startup_inputs_commit" "$TARGET_COMMIT"; then
  fail "Rollback API target predates startup inputs: ${startup_inputs_commit}."
fi

# Runner is restored first. Its embedded CLI must support template pull, and
# the API must serve it without sending template mounts to newer Runners.
if ! template_guidance_bundle_reader_commit=$(git show "origin/main:${TEMPLATE_GUIDANCE_BUNDLE_READER_PATH}"); then
  fail "Cannot read the template guidance bundle reader rollback floor from main."
fi
if [[ ! "$template_guidance_bundle_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid template guidance bundle reader rollback floor."
fi
if ! git merge-base --is-ancestor "$template_guidance_bundle_reader_commit" origin/main; then
  fail "Template guidance bundle reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$template_guidance_bundle_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates on-demand template resolution: ${template_guidance_bundle_reader_commit}."
fi

# API rollback must read diagnostic snapshots that omit template ordering anchors.
if ! template_guidance_bundle_writer_commit=$(git show "origin/main:${TEMPLATE_GUIDANCE_BUNDLE_WRITER_PATH}"); then
  fail "Cannot read the template guidance bundle writer rollback floor from main."
fi
if [[ ! "$template_guidance_bundle_writer_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid template guidance bundle writer rollback floor."
fi
if ! git merge-base --is-ancestor "$template_guidance_bundle_writer_commit" origin/main; then
  fail "Template guidance bundle writer rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$template_guidance_bundle_writer_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates anchor-free template diagnostics readers: ${template_guidance_bundle_writer_commit}."
fi

# Native Workflow writers no longer leave background-job anchors for old APIs.
# Resolve the preparation on main, independently of the artifact being restored.
workflow_task_fact_reader_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$WORKFLOW_TASK_FACT_READER_PATH" | sed -n '1p')
if [[ ! "$workflow_task_fact_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Workflow task-fact reader on main."
fi
if ! git merge-base --is-ancestor "$workflow_task_fact_reader_commit" origin/main; then
  fail "Workflow task-fact reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$workflow_task_fact_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Workflow task-fact reader: ${workflow_task_fact_reader_commit}."
fi

# Reference-only claims require the corrected archive reader. Keep the API
# producer floor independent of the selected Runner reader artifact.
content_bundle_archive_reader_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CONTENT_BUNDLE_ARCHIVE_READER_PATH" | sed -n '1p')
if [[ ! "$content_bundle_archive_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged content bundle archive reader on main."
fi
if ! git merge-base --is-ancestor "$content_bundle_archive_reader_commit" origin/main; then
  fail "Content bundle archive reader rollback floor is not on main."
fi

# Retained decoded-v1 entries can outlive the wider writer. Read main's floor
# before provider access, then check the independently selected Runner below.
if ! decoded_storage_capacity_reader_commit=$(git show "origin/main:${DECODED_STORAGE_CAPACITY_READER_PATH}"); then
  fail "Cannot read the decoded storage capacity reader rollback floor from main."
fi
if [[ ! "$decoded_storage_capacity_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid decoded storage capacity reader rollback floor."
fi
if ! git merge-base --is-ancestor "$decoded_storage_capacity_reader_commit" origin/main; then
  fail "Decoded storage capacity reader rollback floor is not on main."
fi

# Slim 8-field Home cache metadata.json files survive Runner rollback on host
# disk. Pre-#57162 Runners reject them under strict 18-field decoding; read
# main's floor before provider access, then check the resolved Runner tag below.
if ! home_cache_slim_metadata_reader_commit=$(git show "origin/main:${HOME_CACHE_SLIM_METADATA_READER_PATH}"); then
  fail "Cannot read the home cache slim metadata reader rollback floor from main."
fi
if [[ ! "$home_cache_slim_metadata_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid home cache slim metadata reader rollback floor."
fi
if ! git merge-base --is-ancestor "$home_cache_slim_metadata_reader_commit" origin/main; then
  fail "Home cache slim metadata reader rollback floor is not on main."
fi

# Router generates billing request IDs after removing its legacy header input.
# #43113 records the response ID in MITM; earlier Runner artifacts would retain
# their locally generated ID and lose the billing association after rollback.
if ! data_router_response_id_commit=$(git show "origin/main:${DATA_ROUTER_RESPONSE_ID_PATH}"); then
  fail "Cannot read the Data Router response ID rollback floor from main."
fi
if [[ ! "$data_router_response_id_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Data Router response ID rollback floor."
fi
if ! git merge-base --is-ancestor "$data_router_response_id_commit" origin/main; then
  fail "Data Router response ID rollback floor is not on main."
fi

# The GitHub manifest mirror is retired. Every supported API must read the
# authoritative R2 manifest introduced by #43047, including after a rollback.
if ! desktop_manifest_r2_reader_commit=$(git show "origin/main:${DESKTOP_MANIFEST_R2_READER_PATH}"); then
  fail "Cannot read the Desktop manifest R2 reader rollback floor from main."
fi
if [[ ! "$desktop_manifest_r2_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Desktop manifest R2 reader rollback floor."
fi
if ! git merge-base --is-ancestor "$desktop_manifest_r2_reader_commit" origin/main; then
  fail "Desktop manifest R2 reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$desktop_manifest_r2_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Desktop manifest R2 reader: ${desktop_manifest_r2_reader_commit}."
fi

# Router serves only stateless MCP 2026-07-28. #43447 moved every API request to
# that revision; earlier APIs send envelope-less JSON-RPC that Router rejects,
# so Run-end billing lookups would fail without retry.
if ! data_router_stateless_mcp_api_commit=$(git show "origin/main:${DATA_ROUTER_STATELESS_MCP_API_PATH}"); then
  fail "Cannot read the Data Router stateless MCP API rollback floor from main."
fi
if [[ ! "$data_router_stateless_mcp_api_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Data Router stateless MCP API rollback floor."
fi
if ! git merge-base --is-ancestor "$data_router_stateless_mcp_api_commit" origin/main; then
  fail "Data Router stateless MCP API rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$data_router_stateless_mcp_api_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Data Router stateless MCP requests: ${data_router_stateless_mcp_api_commit}."
fi

# Larger Runner inventories remain reachable during independent API rollback.
# Keep #43397's prepared receiver even if the selected Runner advertises less.
if ! home_cache_capacity_reader_commit=$(git show "origin/main:${HOME_CACHE_CAPACITY_READER_PATH}"); then
  fail "Cannot read the home cache capacity reader rollback floor from main."
fi
if [[ ! "$home_cache_capacity_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid home cache capacity reader rollback floor."
fi
if ! git merge-base --is-ancestor "$home_cache_capacity_reader_commit" origin/main; then
  fail "Home cache capacity reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$home_cache_capacity_reader_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the home cache capacity reader: ${home_cache_capacity_reader_commit}."
fi

# Restrictive Run references no longer perform the old cascade/SET NULL work.
# Keep the separately deployed preparation available for rollback.
if ! run_reference_preparation_commit=$(git show "origin/main:${RUN_REFERENCE_PREPARATION_PATH}"); then
  fail "Cannot read the Run reference preparation rollback floor from main."
fi
if [[ ! "$run_reference_preparation_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Run reference preparation rollback floor."
fi
if ! git merge-base --is-ancestor "$run_reference_preparation_commit" origin/main; then
  fail "Run reference preparation rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$run_reference_preparation_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates explicit Run reference cleanup: ${run_reference_preparation_commit}."
fi

# The Memory protocol floor comes from main, not the selected rollback target.
# Reject C's compatibility SQL before this resolver selects provider artifacts.
if ! member_memory_protocol_commit=$(git show "origin/main:${MEMBER_MEMORY_PROTOCOL_PATH}"); then
  fail "Cannot read the member Memory protocol rollback floor from main."
fi
if [[ ! "$member_memory_protocol_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid member Memory protocol rollback floor."
fi
if ! git merge-base --is-ancestor "$member_memory_protocol_commit" origin/main; then
  fail "Member Memory protocol rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$member_memory_protocol_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates the supported member Memory protocol: ${member_memory_protocol_commit}."
fi


# The deployed preparation stopped selecting and writing both widget push columns.
# Candidate rollbacks at or after this release work with the contracted schema.
widget_push_columns_floor_path=.github/rollback-floors/ios-widget-push-columns-independent-api
if ! widget_push_columns_floor=$(git show "origin/main:${widget_push_columns_floor_path}"); then
  fail "Cannot read the iOS widget push columns rollback floor from main."
fi
if [[ ! "$widget_push_columns_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid iOS widget push columns rollback floor."
fi
if ! git merge-base --is-ancestor "$widget_push_columns_floor" origin/main; then
  fail "iOS widget push columns rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$widget_push_columns_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the iOS widget push columns retirement: ${widget_push_columns_floor}."
fi

# Web and installed iOS clients may submit Later after a client rollback.
if ! later_feedback_floor=$(git show origin/main:.github/rollback-floors/suggestion-later-feedback); then
  fail "Cannot read the Later suggestion feedback rollback floor from main."
fi
if [[ ! "$later_feedback_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Later suggestion feedback rollback floor."
fi
if ! git merge-base --is-ancestor "$later_feedback_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates Later suggestion feedback support: ${later_feedback_floor}."
fi

# Only artifacts with Agent connector SQL retirement support the contracted schema.
agent_connector_schema_floor_path=.github/rollback-floors/agent-connector-schema-independent-api
if ! agent_connector_schema_floor=$(git show "origin/main:${agent_connector_schema_floor_path}"); then
  fail "Cannot read the Agent connector schema rollback floor from main."
fi
if [[ ! "$agent_connector_schema_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Agent connector schema rollback floor."
fi
if ! git merge-base --is-ancestor "$agent_connector_schema_floor" origin/main; then
  fail "Agent connector schema rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$agent_connector_schema_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Agent connector schema retirement: ${agent_connector_schema_floor}."
fi

# #49933 removed every API reader of the Agent profile copy and metadata
# function that migration 1616 created. API 2.103.1 and 2.103.2 still query
# them, so neither can serve after that storage is dropped.
agent_api_profile_floor_path=.github/rollback-floors/agent-api-profile-independent-api
if ! agent_api_profile_floor=$(git show "origin/main:${agent_api_profile_floor_path}"); then
  fail "Cannot read the Agent API profile rollback floor from main."
fi
if [[ ! "$agent_api_profile_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Agent API profile rollback floor."
fi
if ! git merge-base --is-ancestor "$agent_api_profile_floor" origin/main; then
  fail "Agent API profile rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$agent_api_profile_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the Agent API profile retirement: ${agent_api_profile_floor}."
fi

# #50060 reads Custom Connector Skill publications directly from the connector
# table. Earlier artifacts still need the view removed by migration 1620.
connector_skill_view_floor_path=.github/rollback-floors/custom-connector-skill-publication-view-independent-api
if ! connector_skill_view_floor=$(git show "origin/main:${connector_skill_view_floor_path}"); then
  fail "Cannot read the Custom Connector Skill view rollback floor from main."
fi
if [[ ! "$connector_skill_view_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Custom Connector Skill view rollback floor."
fi
if ! git merge-base --is-ancestor "$connector_skill_view_floor" origin/main; then
  fail "Custom Connector Skill view rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$connector_skill_view_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates direct Custom Connector Skill publication reads: ${connector_skill_view_floor}."
fi

# #52940 removed default_enabled_for_chats from connector account SQL and
# includes #52321's removal of Chat-specific override reads and writes.
member_connector_policy_floor_path=.github/rollback-floors/member-connector-account-policy
if ! member_connector_policy_floor=$(git show "origin/main:${member_connector_policy_floor_path}"); then
  fail "Cannot read the member Connector account policy rollback floor from main."
fi
if [[ ! "$member_connector_policy_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid member Connector account policy rollback floor."
fi
if ! git merge-base --is-ancestor "$member_connector_policy_floor" origin/main; then
  fail "Member Connector account policy rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$member_connector_policy_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the column-independent Connector account API: ${member_connector_policy_floor}."
fi

# Runner promotion precedes API promotion during rollback. Both artifacts must
# retain the Release 1 activity and integration heartbeat protocol (#52348).
if ! run_events_floor=$(git show "origin/main:${RUN_EVENTS_RELEASE_1_PATH}"); then
  fail "Cannot read the Run events Release 1 rollback floor from main."
fi
if [[ ! "$run_events_floor" =~ ^[0-9a-f]{40}$ ]] || ! git merge-base --is-ancestor "$run_events_floor" origin/main; then
  fail "Invalid Run events Release 1 rollback floor on main."
fi
if ! git merge-base --is-ancestor "$run_events_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates Run events Release 1: ${run_events_floor}."
fi

# Release 2 removed the runtime SQL dependency on the four retired columns.
if ! run_events_columns_independent_api=$(git show "origin/main:${RUN_EVENTS_COLUMNS_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the Run events column-independent API rollback floor from main."
fi
if [[ ! "$run_events_columns_independent_api" =~ ^[0-9a-f]{40}$ ]] || ! git merge-base --is-ancestor "$run_events_columns_independent_api" origin/main; then
  fail "Invalid Run events column-independent API rollback floor on main."
fi
if ! git merge-base --is-ancestor "$run_events_columns_independent_api" "$TARGET_COMMIT"; then
  fail "Rollback API target predates the Run events column-independent API: ${run_events_columns_independent_api}."
fi

# Current Runners require the full catalog GET, including while a paired
# rollback is switching the Runner and API independently.
if ! catalog_get_floor=$(git show "origin/main:.github/rollback-floors/runner-firewall-catalog-get"); then
  fail "Cannot read the Runner firewall catalog GET rollback floor from main."
fi
if [[ ! "$catalog_get_floor" =~ ^[0-9a-f]{40}$ ]] || ! git merge-base --is-ancestor "$catalog_get_floor" origin/main; then
  fail "Invalid Runner firewall catalog GET rollback floor on main."
fi
if ! git merge-base --is-ancestor "$catalog_get_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates Runner firewall catalog GET: ${catalog_get_floor}."
fi

# The CLI shipped with Runner must use Browser RPC. The same cutover includes
# the official-Runner Browser routes required by that RPC on the API.
if ! retired_remote_storage_floor=$(git show "origin/main:.github/rollback-floors/retired-remote-storage"); then
  fail "Cannot read the retired remote storage rollback floor from main."
fi
if [[ ! "$retired_remote_storage_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid retired remote storage rollback floor."
fi
if ! git merge-base --is-ancestor "$retired_remote_storage_floor" origin/main; then
  fail "retired remote storage rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$retired_remote_storage_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates remote storage retirement preparation: ${retired_remote_storage_floor}."
fi

# #55976 removed all API reads/writes to computer_use_authorization_requests
# and phone_use_grants and retired FeatureSwitchKey.RemoteDevices. Migration
# 1754 drops both tables and strips stale "remoteDevices" switch keys, so
# earlier APIs would fail against the contracted schema.
if ! legacy_remote_auth_retired_api_floor=$(git show "origin/main:${LEGACY_REMOTE_AUTH_RETIRED_API_PATH}"); then
  fail "Cannot read the legacy remote authorization retirement rollback floor from main."
fi
if [[ ! "$legacy_remote_auth_retired_api_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid legacy remote authorization retirement rollback floor."
fi
if ! git merge-base --is-ancestor "$legacy_remote_auth_retired_api_floor" origin/main; then
  fail "Legacy remote authorization retirement rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$legacy_remote_auth_retired_api_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates legacy remote authorization retirement: ${legacy_remote_auth_retired_api_floor}."
fi

if ! runner_browser_rpc_floor=$(git show "origin/main:.github/rollback-floors/runner-browser-rpc"); then
  fail "Cannot read the Runner Browser RPC rollback floor from main."
fi
if [[ ! "$runner_browser_rpc_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Runner Browser RPC rollback floor."
fi
if ! git merge-base --is-ancestor "$runner_browser_rpc_floor" origin/main; then
  fail "Runner Browser RPC rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$runner_browser_rpc_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates Runner Browser RPC cutover: ${runner_browser_rpc_floor}."
fi

# A Beta API re-evaluates the switch at registration and ticket issuance.
# Keep the first GA writer even when the Runner already supports Thread nodes.
thread_nodes_ga_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$THREAD_NODES_GA_API_PATH" | sed -n '1p')
if [[ ! "$thread_nodes_ga_commit" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$thread_nodes_ga_commit" origin/main; then
  fail "Cannot resolve the Thread nodes GA API floor on main."
fi
if ! git merge-base --is-ancestor "$thread_nodes_ga_commit" "$TARGET_COMMIT"; then
  fail "Rollback target predates Thread nodes GA: ${thread_nodes_ga_commit}."
fi

# The GA API still joins sandbox_nodes during Thread discovery. Rollback
# restores artifacts only, so require the API that retired both lease tables.
if ! sandbox_lease_floor=$(git show "origin/main:${SANDBOX_LEASE_INDEPENDENT_API_PATH}") ||
  [[ ! "$sandbox_lease_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$sandbox_lease_floor" origin/main; then
  fail "Cannot resolve the sandbox lease independent API floor on main."
fi
if ! git merge-base --is-ancestor "$sandbox_lease_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates sandbox lease retirement: ${sandbox_lease_floor}."
fi

# Before #58909, completing a Run wrote to api_tasks in the same statement.
# Rolling back the API cannot restore that table.
if ! api_task_floor=$(git show "origin/main:${API_TASK_RETIREMENT_PATH}") ||
  [[ ! "$api_task_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$api_task_floor" origin/main; then
  fail "Cannot resolve the API task retirement floor on main."
fi
if ! git merge-base --is-ancestor "$api_task_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates API task retirement: ${api_task_floor}."
fi

# Persisted host kinds survive rollback. Keep both the API reader and the
# Web minimum that prevents older tabs from requesting those audit pages.
# This floor also covers canonical remote directory kinds (#59009).
remote_audit_api_floor=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$REMOTE_AUDIT_API_PATH" | sed -n '1p')
if [[ ! "$remote_audit_api_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$remote_audit_api_floor" origin/main; then
  fail "Cannot resolve the remote audit API floor on main."
fi
if ! git merge-base --is-ancestor "$remote_audit_api_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the remote audit App minimum: ${remote_audit_api_floor}."
fi

# After the post-promotion column drop, the previous API can no longer
# read or update computer_use_hosts, even for endpoint-aware clients.
node_endpoint_floor=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$NODE_ENDPOINT_API_PATH" | sed -n '1p')
if [[ ! "$node_endpoint_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$node_endpoint_floor" origin/main; then
  fail "Cannot resolve the endpoint-only host API floor on main."
fi
if ! git merge-base --is-ancestor "$node_endpoint_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates endpoint-only host registration: ${node_endpoint_floor}."
fi

# Installed hosts and draining Guests can keep sending v3 state and network
# requests after a rollback. Both destinations must include the receivers.
if ! node_v3_hosts_floor=$(git show "origin/main:${NODE_V3_HOSTS_PATH}") ||
  [[ ! "$node_v3_hosts_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$node_v3_hosts_floor" origin/main; then
  fail "Cannot resolve the v3 host floor on main."
fi
if ! git merge-base --is-ancestor "$node_v3_hosts_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates v3 host support: ${node_v3_hosts_floor}."
fi

# Outgoing Guests can still publish epoch-only presence after Runner rolls back.
sandbox_network_api=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$SANDBOX_NETWORK_API_PATH" | sed -n '1p')
if [[ ! "$sandbox_network_api" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$sandbox_network_api" origin/main; then
  fail "Cannot resolve the Sandbox network API floor on main."
fi
if ! git merge-base --is-ancestor "$sandbox_network_api" "$TARGET_COMMIT"; then
  fail "Rollback API requires a Sandbox network capability flag: ${sandbox_network_api}."
fi

# The App and outgoing CLIs require v2 even during rollback. Require
# Yamux enabled by default (#55814) on the API and the paired Runner
# release. The relay no longer accepts the old direct-pipe mode.
if ! node_tunnel_v2_floor=$(git show "origin/main:${NODE_TUNNEL_V2_PATH}"); then
  fail "Cannot read the node tunnel v2 rollback floor from main."
fi
if [[ ! "$node_tunnel_v2_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid node tunnel v2 rollback floor."
fi
if ! git merge-base --is-ancestor "$node_tunnel_v2_floor" origin/main; then
  fail "Node tunnel v2 rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$node_tunnel_v2_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates node tunnel v2: ${node_tunnel_v2_floor}."
fi

# Remote Shell Release 3a (#55698) removed the last API readers and writers of
# computer_use_commands and computer_use_command_audit_events, and migration
# 1744 drops both tables. Earlier APIs still delete from them when a device is
# deleted and in the retention cron, so they would fail against the contracted
# schema.
if ! remote_shell_command_tables_floor=$(git show "origin/main:${REMOTE_SHELL_COMMAND_TABLES_INDEPENDENT_API_PATH}"); then
  fail "Cannot read the remote shell command tables rollback floor from main."
fi
if [[ ! "$remote_shell_command_tables_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid remote shell command tables rollback floor."
fi
if ! git merge-base --is-ancestor "$remote_shell_command_tables_floor" origin/main; then
  fail "Remote shell command tables rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$remote_shell_command_tables_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the remote shell command table retirement: ${remote_shell_command_tables_floor}."
fi

# #55691 moved every Run reader and terminal decision to active_agent_runs.
# Later APIs stop writing agent_runs, so their Runs have no agent_runs row.
# Earlier APIs decide completion, cancellation and timeout from agent_runs and
# could not settle those Runs.
if ! active_agent_runs_only_floor=$(git show "origin/main:${ACTIVE_AGENT_RUNS_ONLY_API_PATH}"); then
  fail "Cannot read the active-agent-runs-only rollback floor from main."
fi
if [[ ! "$active_agent_runs_only_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid active-agent-runs-only rollback floor."
fi
if ! git merge-base --is-ancestor "$active_agent_runs_only_floor" origin/main; then
  fail "Active-agent-runs-only rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$active_agent_runs_only_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the active_agent_runs read cutover: ${active_agent_runs_only_floor}."
fi

# Migration 1747 drops agent_runs and chat_output_materializations. APIs
# before #55729 still INSERT and UPDATE agent_runs on launch and terminal
# transitions, and APIs before #55734 (the active-run latest-result change) still
# read and write chat_output_materializations, so they fail once the tables are
# gone. The floor is #55734's merge commit, which follows #55729 on main.
if ! run_history_tables_dropped_floor=$(git show "origin/main:${RUN_HISTORY_TABLES_DROPPED_API_PATH}"); then
  fail "Cannot read the run-history-tables-dropped rollback floor from main."
fi
if [[ ! "$run_history_tables_dropped_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid run-history-tables-dropped rollback floor."
fi
if ! git merge-base --is-ancestor "$run_history_tables_dropped_floor" origin/main; then
  fail "Run-history-tables-dropped rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$run_history_tables_dropped_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the agent_runs and chat_output_materializations drop: ${run_history_tables_dropped_floor}."
fi

# Migration 1748 drops seven retired active_agent_runs columns: debug_run,
# framework, framework_session_id, prompt, last_event_sequence,
# latest_result_sequence and latest_result_text. APIs before #55743 still write
# debug_run and prompt on launch, the native session identity on capture and
# the latest result on output, and read them during completion, so they fail
# against the contracted table. The floor is #55743's merge commit.
if ! active_run_retired_columns_dropped_floor=$(git show "origin/main:${ACTIVE_RUN_RETIRED_COLUMNS_DROPPED_API_PATH}"); then
  fail "Cannot read the active-run-retired-columns-dropped rollback floor from main."
fi
if [[ ! "$active_run_retired_columns_dropped_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid active-run-retired-columns-dropped rollback floor."
fi
if ! git merge-base --is-ancestor "$active_run_retired_columns_dropped_floor" origin/main; then
  fail "Active-run-retired-columns-dropped rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$active_run_retired_columns_dropped_floor" "$TARGET_COMMIT"; then
  fail "Rollback target predates the retired active_agent_runs column drop: ${active_run_retired_columns_dropped_floor}."
fi

# #54587 only relaxed persisted/SQL completion reads while keeping mountPath
# required on runStorageOutputSchema. #54628 retired mountPath from both
# /api/webhooks/run/complete request validation and Guest completion payloads,
# so rollback API targets before #54628 reject live Guest /complete requests.
optional_storage_mount_path_floor_path=.github/rollback-floors/optional-storage-mount-path-completion-reader
if ! optional_storage_mount_path_floor=$(git show "origin/main:${optional_storage_mount_path_floor_path}"); then
  fail "Cannot read the optional storage mountPath completion reader rollback floor from main."
fi
if [[ ! "$optional_storage_mount_path_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid optional storage mountPath completion reader rollback floor."
fi
if ! git merge-base --is-ancestor "$optional_storage_mount_path_floor" origin/main; then
  fail "Optional storage mountPath completion reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$optional_storage_mount_path_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates mountPath-free storage output completion requests: ${optional_storage_mount_path_floor}."
fi

# The active-installation partial index no longer supports the outgoing Lark
# writer's explicit ON CONFLICT column target. Connection ownership is also
# required after its backfill. Keep #55325's explicit organization writer,
# which includes the index preparation, on every API rollback.
feishu_active_installation_api_path=.github/rollback-floors/feishu-active-installation-api
if ! feishu_active_installation_api=$(git show "origin/main:${feishu_active_installation_api_path}"); then
  fail "Cannot read the Feishu active-installation API rollback floor from main."
fi
if [[ ! "$feishu_active_installation_api" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Feishu active-installation API rollback floor."
fi
if ! git merge-base --is-ancestor "$feishu_active_installation_api" origin/main; then
  fail "Feishu active-installation API rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$feishu_active_installation_api" "$TARGET_COMMIT"; then
  fail "Rollback API target predates the Feishu account-owned connection writer: ${feishu_active_installation_api}."
fi

# Android share previews rely on #55959 (including #55896) reading whole Unicode
# code points so external URLs stay intact without copying a detached suffix.
if ! artifact_url_scanner_floor=$(git show origin/main:.github/rollback-floors/artifact-url-scanner-api); then
  fail "Cannot read the artifact URL scanner rollback floor from main."
fi
if [[ ! "$artifact_url_scanner_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid artifact URL scanner rollback floor."
fi
if ! git merge-base --is-ancestor "$artifact_url_scanner_floor" origin/main; then
  fail "Artifact URL scanner rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$artifact_url_scanner_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates the artifact URL scanner fix: ${artifact_url_scanner_floor}."
fi

# Migration 1788 drops the six people-search campaign tables created by #57298.
# PR #57310 (shipped in #57349) read and wrote those tables, and #57367 removed
# all campaign API/CLI callers and the peopleCampaign feature switch. Pin the
# floor to #57367 so rollback cannot select an API that still queries them.
if ! campaign_tables_dropped_floor=$(git show origin/main:.github/rollback-floors/campaign-tables-dropped-api); then
  fail "Cannot read the campaign tables dropped rollback floor from main."
fi
if [[ ! "$campaign_tables_dropped_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid campaign tables dropped rollback floor."
fi
if ! git merge-base --is-ancestor "$campaign_tables_dropped_floor" origin/main; then
  fail "Campaign tables dropped rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$campaign_tables_dropped_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates the campaign table retirement: ${campaign_tables_dropped_floor}."
fi

# API 3.70.1 removed the last readers and writers of both Phone Use tables.
if ! phone_use_independent_floor=$(git show origin/main:.github/rollback-floors/phone-use-independent-api); then
  fail "Cannot read the Phone Use API rollback floor from main."
fi
if [[ ! "$phone_use_independent_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid Phone Use API rollback floor."
fi
if ! git merge-base --is-ancestor "$phone_use_independent_floor" origin/main; then
  fail "Phone Use API rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$phone_use_independent_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates Phone Use retirement: ${phone_use_independent_floor}."
fi

# #59226 scopes shared usage reads and reset conflicts to the null-email index.
if ! shared_subscription_usage_floor=$(git show origin/main:.github/rollback-floors/shared-subscription-usage-api); then
  fail "Cannot read the shared subscription usage API rollback floor from main."
fi
if [[ ! "$shared_subscription_usage_floor" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid shared subscription usage API rollback floor."
fi
if ! git merge-base --is-ancestor "$shared_subscription_usage_floor" origin/main; then
  fail "Shared subscription usage API rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$shared_subscription_usage_floor" "$TARGET_COMMIT"; then
  fail "Rollback API target predates shared subscription usage: ${shared_subscription_usage_floor}."
fi

# Older APIs unconditionally query chat_instant during suggestions cleanup.
chat_instant_retirement=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$CHAT_INSTANT_RETIREMENT_PATH" | sed -n '1p')
if [[ ! "$chat_instant_retirement" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged chat_instant retirement on main."
fi
if ! git merge-base --is-ancestor "$chat_instant_retirement" "$TARGET_COMMIT"; then
  fail "Rollback API target predates chat_instant retirement: ${chat_instant_retirement}."
fi

. "${script_dir}/../runner/runner-image-target.sh"
runner_version=$(git show "${TARGET_COMMIT}:crates/runner/Cargo.toml" \
  | sed -nE 's/^version = "([^"]+)"/\1/p' \
  | head -1)
if [ -z "$runner_version" ]; then
  fail "Could not resolve Runner version from ${TARGET_COMMIT}."
fi

runner_tag=$(runner_image_release_tag "$runner_version")
runner_tag_commit=$(git rev-list -n 1 "$runner_tag" || true)
if [ -z "$runner_tag_commit" ] || ! git merge-base --is-ancestor "$runner_tag_commit" "$TARGET_COMMIT"; then
  fail "Runner release ${runner_tag} is not reachable from ${TARGET_COMMIT}."
fi
# The serving API may already rely on Guest-owned Antigravity auth during
# Runner-first rollback. Check the Runner tag independently of the API target.
if ! antigravity_guest_auth_floor=$(git show "origin/main:.github/rollback-floors/antigravity-guest-auth-synthesis"); then
  fail "Cannot read the Antigravity Guest auth rollback floor from main."
fi
if [[ ! "$antigravity_guest_auth_floor" =~ ^[0-9a-f]{40}$ ]] || ! git merge-base --is-ancestor "$antigravity_guest_auth_floor" origin/main; then
  fail "Invalid Antigravity Guest auth rollback floor on main."
fi
if ! git merge-base --is-ancestor "$antigravity_guest_auth_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates Antigravity Guest auth synthesis: ${antigravity_guest_auth_floor}."
fi
if ! git merge-base --is-ancestor "$catalog_get_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates Runner firewall catalog GET: ${catalog_get_floor}."
fi
if ! git merge-base --is-ancestor "$retired_remote_storage_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates remote storage retirement preparation: ${retired_remote_storage_floor}."
fi
if ! git merge-base --is-ancestor "$runner_browser_rpc_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates Runner Browser RPC cutover: ${runner_browser_rpc_floor}."
fi
# Runner can roll back first, so the tag must support the serving API's HTTP controls.
if ! batched_control_floor=$(git show "origin/main:.github/rollback-floors/runner-batched-control") ||
  [[ ! "$batched_control_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$batched_control_floor" origin/main; then
  fail "Invalid Runner batched control rollback floor on main."
fi
if ! git merge-base --is-ancestor "$batched_control_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} is below the HTTP control rollback floor: ${batched_control_floor}."
fi
runner_direct_debug_axiom_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$RUNNER_DIRECT_DEBUG_AXIOM_PATH" | sed -n '1p')
if [[ ! "$runner_direct_debug_axiom_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Runner direct debug Axiom rollback floor on main."
fi
if ! git merge-base --is-ancestor "$runner_direct_debug_axiom_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates direct debug Axiom delivery: ${runner_direct_debug_axiom_commit}."
fi
if ! git merge-base --is-ancestor "$run_events_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates Run events Release 1: ${run_events_floor}."
fi
if ! git merge-base --is-ancestor "$node_tunnel_v2_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates node tunnel v2: ${node_tunnel_v2_floor}."
fi
# Runner can roll back first. Check the actual tag, even on a newer API release.
if ! git merge-base --is-ancestor "$node_v3_hosts_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates v3 host support: ${node_v3_hosts_floor}."
fi
# The serving API requires the bundled CLI to dial by service and the Guest
# to refresh via state. Runner may be promoted before the API changes.
if ! node_v3_callers=$(git show "origin/main:${NODE_V3_CALLERS_RUNNER_PATH}") ||
  [[ ! "$node_v3_callers" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$node_v3_callers" origin/main; then
  fail "Cannot resolve the v3 caller Runner floor on main."
fi
if ! git merge-base --is-ancestor "$node_v3_callers" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates v3 callers: ${node_v3_callers}."
fi
# Its Node must also start without the retired dispatch selector.
if ! thread_nodes_runner_floor=$(git show "origin/main:${THREAD_NODES_RUNNER_PATH}") ||
  [[ ! "$thread_nodes_runner_floor" =~ ^[0-9a-f]{40}$ ]] ||
  ! git merge-base --is-ancestor "$thread_nodes_runner_floor" origin/main; then
  fail "Cannot resolve the Thread nodes Runner floor on main."
fi
if ! git merge-base --is-ancestor "$thread_nodes_runner_floor" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} requires the retired Thread node selector: ${thread_nodes_runner_floor}."
fi
# The production API can keep sending gzip while Runner rollback runs.
if ! git merge-base --is-ancestor "$DIRECT_DISPATCH_GZIP_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates gzip direct dispatch: ${DIRECT_DISPATCH_GZIP_READER_COMMIT}."
fi

# The active Runner requires namespaced placeholders from its API writer.
# The resolved Runner tag must contain the cutover and be an ancestor of the API target.
if ! model_provider_placeholder_reader_commit=$(git show "origin/main:${MODEL_PROVIDER_PLACEHOLDER_READER_PATH}"); then
  fail "Cannot read the model-provider placeholder reader rollback floor from main."
fi
if [[ ! "$model_provider_placeholder_reader_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Missing or invalid model-provider placeholder reader rollback floor."
fi
if ! git merge-base --is-ancestor "$model_provider_placeholder_reader_commit" origin/main; then
  fail "Model-provider placeholder reader rollback floor is not on main."
fi
if ! git merge-base --is-ancestor "$model_provider_placeholder_reader_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the model-provider placeholder cutover: ${model_provider_placeholder_reader_commit}."
fi

teams_upload_v2_cli_commit=$(git log --reverse --first-parent --diff-filter=A --format=%H \
  origin/main -- "$TEAMS_UPLOAD_V2_CLI_PATH" | sed -n '1p')
if [[ ! "$teams_upload_v2_cli_commit" =~ ^[0-9a-f]{40}$ ]]; then
  fail "Cannot resolve the merged Teams v2 upload CLI on main."
fi
if ! git merge-base --is-ancestor "$teams_upload_v2_cli_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the Teams v2 upload CLI: ${teams_upload_v2_cli_commit}."
fi
if ! git merge-base --is-ancestor "$DAV_FIREWALL_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates DAV firewall method support: ${DAV_FIREWALL_READER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$PROJECT_READER_PREPARATION_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the Project CLI readers: ${PROJECT_READER_PREPARATION_COMMIT}."
fi
if ! git merge-base --is-ancestor "$BLANK_SANDBOX_STATUS_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the blank sandbox status reader: ${BLANK_SANDBOX_STATUS_READER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$PROVIDER_BALANCE_FAILURE_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates structured provider balance failures: ${PROVIDER_BALANCE_FAILURE_COMMIT}."
fi
if ! git merge-base --is-ancestor "$BUNDLED_ONLY_CLI_RUNNER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates bundled-only CLI startup: ${BUNDLED_ONLY_CLI_RUNNER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$REMOTE_DIRECTORY_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the remote directory reader: ${REMOTE_DIRECTORY_READER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$PAIR_FREE_DISK_TELEMETRY_WRITER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the pair-free disk telemetry writer: ${PAIR_FREE_DISK_TELEMETRY_WRITER_COMMIT}."
fi
if ! git merge-base --is-ancestor "$GUEST_STORAGE_OUTPUT_COMPLETION_WRITER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the Guest Storage-output completion writer: ${GUEST_STORAGE_OUTPUT_COMPLETION_WRITER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$FINALIZING_SOURCE_RUNNER_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the independent finalizing source reader: ${FINALIZING_SOURCE_RUNNER_READER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$AGENT_INSTRUCTIONS_RUNNER_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates inline Agent instructions: ${AGENT_INSTRUCTIONS_RUNNER_READER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$CONTENT_BUNDLE_PREPARATION_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates hash-addressed content bundles: ${CONTENT_BUNDLE_PREPARATION_COMMIT}."
fi

if ! git merge-base --is-ancestor "$content_bundle_archive_reader_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates bounded content bundle archive delivery: ${content_bundle_archive_reader_commit}."
fi

if ! git merge-base --is-ancestor "$startup_inputs_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates startup inputs: ${startup_inputs_commit}."
fi

if ! git merge-base --is-ancestor "$template_guidance_bundle_reader_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates on-demand template resolution: ${template_guidance_bundle_reader_commit}."
fi

if ! git merge-base --is-ancestor "$single_character_skill_runner_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates single-character Skill bundle support: ${single_character_skill_runner_commit}."
fi

if ! git merge-base --is-ancestor "$WORKFLOW_DOWNLOAD_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates Workflow download preparation: ${WORKFLOW_DOWNLOAD_READER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$STAFF_SINGLE_AGENT_READER_COMMIT" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates staff Single Agent preparation: ${STAFF_SINGLE_AGENT_READER_COMMIT}."
fi

if ! git merge-base --is-ancestor "$decoded_storage_capacity_reader_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the decoded storage capacity reader: ${decoded_storage_capacity_reader_commit}."
fi
if ! git merge-base --is-ancestor "$home_cache_slim_metadata_reader_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates the home cache slim metadata reader: ${home_cache_slim_metadata_reader_commit}."
fi
if ! git merge-base --is-ancestor "$workflow_attachments_direct_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates verified Workflow attachment delivery: ${workflow_attachments_direct_commit}."
fi

if ! git merge-base --is-ancestor "$data_router_response_id_commit" "$runner_tag_commit"; then
  fail "Runner release ${runner_tag} predates Data Router response ID tracking: ${data_router_response_id_commit}."
fi

runner_matrix=$("${script_dir}/../runner/runner-host-architecture-groups.sh" target-matrix)
runner_group_count=$(jq -r 'length' <<<"$runner_matrix")
if [ "$runner_group_count" -lt 1 ]; then
  fail "No production Runner host groups found."
fi

# shellcheck source=../runner/runner-release-assets.sh
. "${script_dir}/../runner/runner-release-assets.sh"
runner_assets=$(runner_release_assets_read "$runner_tag")

runner_targets=$(jq -r '.[].target' <<<"$runner_matrix")
while IFS= read -r target; do
  asset_name=$(runner_image_release_asset_name "$runner_version" "$target")
  if ! asset_checksum=$(runner_release_asset_checksum "$asset_name" <<<"$runner_assets"); then
    fail "Runner release ${runner_tag} is missing ${asset_name} or has multiple matching assets."
  fi
  asset_url=$(runner_release_asset_url "$runner_tag" "$asset_name")
  runner_matrix=$(jq -c --arg target "$target" --arg url "$asset_url" --arg checksum "$asset_checksum" '
    map(if .target == $target then . + {asset_url: $url, asset_checksum: $checksum} else . end)
  ' <<<"$runner_matrix")
done <<<"$runner_targets"

{
  echo "runner_matrix=$runner_matrix"
  echo "runner_tag=$runner_tag"
  echo "runner_version=$runner_version"
  echo "target_commit=$TARGET_COMMIT"
} >>"$GITHUB_OUTPUT"

echo "Release target: ${TARGET_COMMIT}"
printf '%s\n' "$release_tags"
echo "Runner target: ${runner_tag}"
jq . <<<"$runner_matrix"
