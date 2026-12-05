import { agentRunColumns } from "../columns/agent-run";

import {
  pgTable,
  index,
  check,
  boolean,
  text,
  varchar,
} from "drizzle-orm/pg-core";
import { sql } from "drizzle-orm";

const migrationColumns = {
  ...agentRunColumns(),
  // Unused application columns retained for API versions that still name them
  // in INSERT projections. Drop them physically in a later release.
  sandboxReuseResult: varchar("sandbox_reuse_result", { length: 50 }),
  homeReuseResult: varchar("workspace_reuse_result", { length: 50 }),
  activeInputEnabled: boolean("active_input_enabled").default(false).notNull(),
  triggerBrief: text("trigger_brief"),
  runnerVersion: varchar("runner_version", { length: 128 }),
};

/**
 * Agent Runs table
 * Created when developer executes agent via SDK
 * Stores an immutable launch snapshot for reproducibility.
 */
export const agentRuns = pgTable("agent_runs", migrationColumns, (table) => {
  return [
    check(
      "agent_runs_selected_model_check",
      sql`${table.selectedModel} IS NULL OR char_length(${table.selectedModel}) > 0`,
    ),
    check(
      "agent_runs_executable_builtin_capture_check",
      sql`NOT (
          ${table.modelProvider} = 'built-in' AND
          ${table.launchSnapshot} IS NOT NULL AND
          ${table.status} IN ('pending', 'running')
        ) OR (
          ${table.selectedModel} IS NOT NULL AND
          ${table.modelRuntimeProvider} IS NOT NULL AND
          char_length(${table.modelRuntimeProvider}) > 0 AND
          ${table.modelRuntimeModel} IS NOT NULL AND
          char_length(${table.modelRuntimeModel}) > 0 AND
          ${table.builtInModelKeyId} IS NOT NULL
        )`,
    ),
    check(
      "agent_runs_canonical_selection_check",
      sql`${table.selectedModel} IS NULL OR (
          ${table.selectedModel} NOT IN ('okou-1.0', 'okou-1.0-pro', 'okou-1.0-max') AND
          ${table.selectedModel} NOT LIKE '@preset/%'
        )`,
    ),
    // Terminal historical executions may have no retained runtime evidence.
    // A partial pair is never an uncaptured execution.
    check(
      "agent_runs_runtime_pair_check",
      sql`(${table.modelRuntimeProvider} IS NULL AND ${table.modelRuntimeModel} IS NULL) OR (
          ${table.modelRuntimeProvider} IS NOT NULL AND char_length(${table.modelRuntimeProvider}) > 0 AND
          ${table.modelRuntimeModel} IS NOT NULL AND char_length(${table.modelRuntimeModel}) > 0
        )`,
    ),
    // The local account binding survives deletion; proven upstream identity
    // can be unknown and is not required to execute a personal subscription.
    check(
      "agent_runs_personal_capture_check",
      sql`${table.modelProvider} NOT IN ('codex-oauth-token', 'claude-code-oauth-token') OR COALESCE((
          ${table.builtInModelKeyId} IS NULL AND ${table.modelUsageProvider} IS NULL AND
          ${table.modelLongContextMinTotalInputTokens} IS NULL AND
          (NOT (${table.launchSnapshot} IS NOT NULL AND ${table.status} IN ('pending', 'running')) OR
            ${table.selectedModel} IS NOT NULL) AND
          (
            (${table.modelRuntimeModel} IS NULL AND NOT (
              ${table.launchSnapshot} IS NOT NULL AND ${table.status} IN ('pending', 'running')
            )) OR (
              ${table.modelRuntimeModel} IS NOT NULL AND
              (${table.modelRuntimeProvider} = ${table.modelProvider} OR (
                ${table.modelProvider} = 'codex-oauth-token' AND
                ${table.modelRuntimeProvider} = 'openai-codex'
              )) AND
              (${table.selectedModel} IS NULL OR ${table.selectedModel} <> 'auto') AND
              ${table.modelProviderId} IS NOT NULL AND (
                ${table.modelProviderAccountIdentity} IS NULL OR
                char_length(${table.modelProviderAccountIdentity}) > 0
              )
            )
          )
        ), false)`,
    ),
    check(
      "agent_runs_builtin_capture_owner_check",
      sql`${table.modelProvider} <> 'built-in' OR COALESCE((
          (${table.modelProviderId} IS NULL OR (
            ${table.status} IN ('completed', 'failed', 'cancelled', 'timeout') AND
            ${table.modelRuntimeProvider} IS NULL AND ${table.modelRuntimeModel} IS NULL AND
            ${table.builtInModelKeyId} IS NULL AND ${table.modelUsageProvider} IS NULL AND
            ${table.modelLongContextMinTotalInputTokens} IS NULL
          )) AND ${table.modelProviderAccountIdentity} IS NULL AND
          (${table.modelRuntimeModel} IS NULL OR (
            ${table.builtInModelKeyId} IS NOT NULL AND
            ${table.modelRuntimeProvider} NOT IN ('codex-oauth-token', 'claude-code-oauth-token')
          )) AND (NOT (
            ${table.launchSnapshot} IS NOT NULL AND ${table.status} IN ('pending', 'running') AND
            ${table.selectedModel} IS NOT DISTINCT FROM 'auto'
          ) OR ${table.modelUsageProvider} IS NOT NULL)
        ), false)`,
    ),
    check(
      "agent_runs_usage_capture_check",
      sql`(${table.modelLongContextMinTotalInputTokens} IS NULL OR (
          ${table.modelUsageProvider} IS NOT NULL AND ${table.modelLongContextMinTotalInputTokens} > 0
        )) AND (${table.modelUsageProvider} IS NULL OR COALESCE((
          char_length(${table.modelUsageProvider}) > 0 AND ${table.modelProvider} = 'built-in' AND
          ${table.modelRuntimeProvider} IS NOT NULL AND ${table.modelRuntimeModel} IS NOT NULL AND
          ${table.builtInModelKeyId} IS NOT NULL
        ), false))`,
    ),
    // Composite index for user listing with time-based sorting
    index("idx_agent_runs_user_created").on(
      table.userId,
      table.createdAt.desc(),
    ),
    index("idx_agent_runs_org").on(table.orgId),
    // Active-run scans filter by status only; heartbeat stays unindexed so
    // heartbeat updates remain HOT.
    index("idx_agent_runs_status").on(table.status),
    // Composite index for org+status queries (concurrency checks, queue listing)
    index("idx_agent_runs_org_status_created").on(
      table.orgId,
      table.status,
      table.createdAt.desc(),
    ),
    index("idx_agent_runs_threadless_created_id")
      .on(table.createdAt, table.id)
      .where(
        sql`${table.triggerSource} IS NOT NULL AND ${table.chatThreadId} IS NULL`,
      ),
    index("idx_agent_runs_chat_thread_id")
      .on(table.chatThreadId)
      .where(sql`${table.chatThreadId} IS NOT NULL`),
    index("idx_agent_runs_chat_executed_order")
      .on(
        table.chatThreadId,
        table.startedAt.desc(),
        table.createdAt.desc(),
        table.id.desc(),
      )
      .where(
        sql`${table.chatThreadId} IS NOT NULL AND ${table.startedAt} IS NOT NULL`,
      ),
    index("idx_agent_runs_workflow_automation")
      .on(table.workflowAutomationId)
      .where(sql`${table.workflowAutomationId} IS NOT NULL`),
    check(
      "agent_runs_autonomy_budget_check",
      sql`${table.autonomyBudget} >= 0 AND ${table.autonomyBudget} <= 128`,
    ),
    check(
      "agent_runs_runner_cancellation_mode_check",
      sql`${table.runnerCancellationMode} IN ('cooperative', 'hard')`,
    ),
    check(
      "agent_runs_metadata_presence_check",
      sql`(
          (
            ${table.triggerSource} IS NULL AND
            ${table.autonomyBudget} IS NULL AND
            ${table.workflowAutomationId} IS NULL AND
            ${table.modelProvider} IS NULL AND
            ${table.modelProviderId} IS NULL AND
            ${table.modelProviderCredentialScope} IS NULL AND
            ${table.selectedModel} IS NULL AND
            ${table.modelRuntimeProvider} IS NULL AND
            ${table.modelRuntimeModel} IS NULL AND
            ${table.builtInModelKeyId} IS NULL AND
            ${table.codexServiceTier} IS NULL AND
            ${table.selectedImageModel} IS NULL AND
            ${table.chatThreadId} IS NULL AND
            ${table.apiStartedAt} IS NULL AND
            ${table.firstAssistantEventAcknowledgedAt} IS NULL AND
            ${table.summary} IS NULL AND
            ${table.triggerBrief} IS NULL
          ) OR (
            ${table.triggerSource} IS NOT NULL AND
            ${table.autonomyBudget} IS NOT NULL
          )
        )`,
    ),
    check(
      "agent_runs_launch_snapshot_check",
      sql`(
          ${table.launchSnapshot} IS NULL OR (
            jsonb_typeof(${table.launchSnapshot}) = 'object' AND
            jsonb_typeof(${table.launchSnapshot} -> 'framework') = 'string' AND
            ${table.launchSnapshot} ->> 'framework' = ANY (
              ARRAY['claude-code', 'codex', 'pi', 'antigravity']
            ) AND
            ((
              jsonb_typeof(
              ${table.launchSnapshot} -> 'runnerProfile'
            ) = 'string' AND
            char_length(${table.launchSnapshot} ->> 'runnerProfile') >= 1 AND
            char_length(${table.launchSnapshot} ->> 'runnerProfile') <= 255 AND
            (
              (
                ${table.launchSnapshot} ?& ARRAY[
                  'schemaVersion',
                  'framework',
                  'runnerProfile'
                ] AND
                (
                  ${table.launchSnapshot} -
                  'schemaVersion' -
                  'framework' -
                  'runnerProfile'
                ) = '{}'::jsonb AND
                ${table.launchSnapshot} -> 'schemaVersion' = '1'::jsonb
              ) OR (
                ${table.launchSnapshot} ?& ARRAY[
                  'schemaVersion',
                  'framework',
                  'runnerProfile',
                  'piMemoryGenerationEnabled'
                ] AND
                (
                  ${table.launchSnapshot} -
                  'schemaVersion' -
                  'framework' -
                  'runnerProfile' -
                  'piMemoryGenerationEnabled'
                ) = '{}'::jsonb AND
                ${table.launchSnapshot} -> 'schemaVersion' = '2'::jsonb AND
                jsonb_typeof(
                  ${table.launchSnapshot} -> 'piMemoryGenerationEnabled'
                ) = 'boolean'
              ) OR (
                ${table.launchSnapshot} ?& ARRAY[
                  'schemaVersion',
                  'framework',
                  'runnerProfile'
                ] AND
                (
                  ${table.launchSnapshot} -
                  'schemaVersion' -
                  'framework' -
                  'runnerProfile'
                ) = '{}'::jsonb AND
                ${table.launchSnapshot} -> 'schemaVersion' IN ('3'::jsonb, '5'::jsonb)
              )
            )
            ) OR (
              ${table.launchSnapshot} ?& ARRAY['schemaVersion', 'framework', 'executionMode', 'inferenceContractVersion'] AND
              (${table.launchSnapshot} - 'schemaVersion' - 'framework' - 'executionMode' - 'inferenceContractVersion') = '{}'::jsonb AND
              ${table.launchSnapshot}->'schemaVersion' = '4'::jsonb AND
              ${table.launchSnapshot}->>'framework' = 'pi' AND
              ${table.launchSnapshot}->'executionMode' = '"api-inference"'::jsonb AND
              ${table.launchSnapshot}->'inferenceContractVersion' = '1'::jsonb
            ))
          )
        )`,
    ),
  ];
});
