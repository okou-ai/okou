import { zodConfig } from "@okouai/eslint-rules/zod";
import { config, oxlint } from "@okouai/eslint-config/base";
import {
  apiLintPlugin,
  sqlSourceParser,
  transactionSqlParser,
} from "@okouai/eslint-rules/api";

export default [
  ...config,
  zodConfig,
  {
    ignores: ["**/dist/**"],
  },
  {
    files: ["src/**/*.ts", "scripts/**/*.ts"],
    plugins: { api: apiLintPlugin },
    rules: { "api/no-new-advisory-lock": "error" },
  },
  {
    files: ["src/**/*.ts", "scripts/**/*.ts"],
    ignores: [
      "**/__tests__/**",
      "**/fixtures/**",
      "**/*.test.ts",
      "**/*.spec.ts",
      "**/test-*.ts",
    ],
    rules: { "api/no-database-trigger": "error" },
  },
  {
    // The current trigger inventory is production schema policy, even though
    // its assertions live in a test script. Existing entries are waived inline.
    files: ["scripts/test-migration-consistency-schema.ts"],
    rules: { "api/no-database-trigger": "error" },
  },
  {
    name: "database-trigger-sql",
    files: ["**/*.sql"],
    languageOptions: { parser: sqlSourceParser },
    plugins: { api: apiLintPlugin },
    rules: { "api/no-database-trigger": "error" },
  },
  {
    // Shipped migrations are immutable. Keep this list explicit so new
    // migrations cannot inherit an exemption by their number or journal entry.
    files: [
      "src/migrations/1078_baseline.sql",
      "src/migrations/1090_show_usage_pack.sql",
      "src/migrations/1098_retire_member_invitation_capability.sql",
      "src/migrations/1110_invalidate_marketing_privacy_epochs.sql",
      "src/migrations/1119_billing_attribution_capture.sql",
      "src/migrations/1171_hosted_publication_manifest_versions.sql",
      "src/migrations/1203_cloudflare_access_org_scope.sql",
      "src/migrations/1217_chat_event_sequence_bridge.sql",
    ],
    rules: { "api/no-database-trigger": "off" },
  },
  {
    files: ["**/*.{ts,tsx,mts,cts,js,jsx,mjs,cjs}"],
    plugins: { api: apiLintPlugin },
    linterOptions: { reportUnusedDisableDirectives: "error" },
    rules: {
      "api/no-db-transaction": "error",
      "api/db-transaction-exemptions": "error",
    },
  },
  {
    files: ["**/*.sql"],
    languageOptions: { parser: transactionSqlParser },
    plugins: { api: apiLintPlugin },
    linterOptions: { reportUnusedDisableDirectives: "error" },
    rules: {
      "api/no-db-transaction": "error",
      "api/db-transaction-exemptions": "error",
    },
  },
  {
    files: ["**/*.{ts,tsx,mts,cts,js,jsx,mjs,cjs,sql}"],
    ignores: [
      "src/operations/chat-thread-mutation.ts",
      "scripts/test-*.ts",
      // Immutable migrations predating the mutation boundary. New SQL is checked.
      "src/migrations/1094_archive_retired_goals.sql",
      "src/migrations/1106_contract_retired_goal_schema.sql",
      "src/migrations/1156_retire_gpt_5_5.sql",
      "src/migrations/1213_retire_sonnet_4_6_opus_4_8_deepseek_v4_pro.sql",
      "src/migrations/1299_model_catalog_stored_selections.sql",
      "src/migrations/1335_clear_unselectable_thread_models_and_unused_model_keys.sql",
      "src/migrations/1336_retire_ultrafast_data.sql",
      "src/migrations/1337_retire_unused_model_route_data.sql",
      "src/migrations/1338_retire_model_route_state.sql",
      "src/migrations/1341_auto_model_selection_null.sql",
      "src/migrations/1359_canonical_selected_model_history.sql",
      "src/migrations/1399_retire_session_conversation_runtime.sql",
      "src/migrations/1452_backfill_thread_executed_predecessor.sql",
      "src/migrations/1463_repair_historical_thread_predecessor_agent.sql",
      "src/migrations/1497_atomic_chat_thread_deletion.sql",
      "src/migrations/1548_copy_staff_single_agent.sql",
      "src/migrations/1567_copy_inactive_single_agent_pilot.sql",
      "src/migrations/1572_copy_inactive_single_agent_batch.sql",
      "src/migrations/1576_activate_active_multi_agent_workspaces.sql",
      "src/migrations/1580_activate_quiet_multi_agent_workspaces.sql",
      "src/migrations/1586_activate_priority_multi_agent_my_okou.sql",
      "src/migrations/1590_activate_remaining_my_okou_workspaces.sql",
      "src/migrations/1594_activate_held_my_okou_workspace.sql",
      "src/migrations/1596_activate_final_my_okou_workspaces.sql",
      "src/migrations/1597_retry_held_my_okou_workspace.sql",
      "src/migrations/1600_chat_thread_org_ownership.sql",
      "src/migrations/1602_retire_chat_thread_reassigned_agent_id.sql",
      "src/migrations/1604_member_run_provenance.sql",
      "src/migrations/1674_backfill_chat_threads_last_terminal_at.sql",
      "src/migrations/1723_add_workspaces_and_host_skills.sql",
      "src/migrations/1724_drop_retired_remote_toggle_columns.sql",
      "src/migrations/1728_merge_workspace_into_project.sql",
      "src/migrations/1743_read_active_runs_in_audit_and_thread_deletion.sql",
      "src/migrations/1745_stop_agent_runs_writes.sql",
      "src/migrations/1747_drop_agent_runs.sql",
    ],
    rules: { "api/no-direct-chat-thread-write": "error" },
  },
  {
    files: ["src/**/*.{ts,sql}"],
    ignores: [
      "src/migrations/1078_baseline.sql",
      "src/migrations/1167_private_artifact_absolute_urls.sql",
      "src/migrations/1185_attachments_are_not_catalog_artifacts.sql",
      "src/migrations/1425_artifact_thread_catalog.sql",
      "src/migrations/1483_repair_web_upload_artifact_threads.sql",
      "src/migrations/1655_backfill_files_and_artifact_access.sql",
      "src/migrations/1656_normalize_video_and_repoint_file_references.sql",
      "src/migrations/1795_repair_hosted_edit_source_urls.sql",
    ],
    rules: { "api/no-direct-artifact-write": "error" },
  },
  {
    files: ["src/**/*.{ts,sql}"],
    ignores: [
      "src/migrations/1501_delete_builtin_connector_local_state.sql",
      "src/migrations/1515_chat_connector_account_access.sql",
      "src/migrations/1522_repair_deleted_chat_connector_accounts.sql",
      "src/migrations/1604_member_run_provenance.sql",
      "src/migrations/1639_connector_account_external_identity.sql",
      "src/migrations/1663_member_policy_connector_deletion.sql",
      "src/migrations/1665_retire_legacy_connector_account_eligibility.sql",
      "src/migrations/1669_decouple_connector_default_eligibility.sql",
      "src/migrations/1719_unified_access_audit.sql",
      "src/migrations/1742_require_connector_deletion_audit.sql",
      "src/migrations/1828_keep_confirmed_gmail_automation_mailbox.sql",
    ],
    rules: { "api/no-direct-connector-write": "error" },
  },
  {
    files: ["src/**/*.{ts,sql}"],
    ignores: [
      "src/migrations/1251_computer_use_commands_required_host_timeout.sql",
      "src/migrations/1369_prepare_computer_use_host_token_retirement.sql",
      "src/migrations/1641_remote_device_access.sql",
      "src/migrations/1689_delete_revoked_desktop_hosts.sql",
      "src/migrations/1826_computer_use_host_kind.sql",
    ],
    rules: { "api/no-direct-remote-device-write": "error" },
  },
  // Public package entry points may aggregate implementation modules.
  {
    files: ["src/schema/*.ts"],
    rules: {
      "okou/no-re-export": "off",
    },
  },
  ...oxlint.buildFromOxlintConfigFile("./.oxlintrc.json"),
];
