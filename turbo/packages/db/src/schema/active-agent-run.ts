import type { RunnerCancellationMode } from "@okouai/api-contracts/contracts/runners";
import type { SandboxStartupPath } from "@okouai/api-contracts/contracts/runner-primitives";
import type {
  AgentRunLaunchSnapshot,
  AgentRunStorageMounts,
} from "@okouai/db/jsonb-contracts/agent-run-session-conversation";
import {
  bigint,
  boolean,
  index,
  integer,
  jsonb,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";

/**
 * The only stored state of a Run, kept while a runner may still work on it.
 * Launch inserts it as the `pending` run with an application-generated UUID,
 * and no other table holds the Run. A never-started run loses it when it turns
 * terminal, and a started run keeps it until its runner reports completion or
 * cleanup declares the runner gone. Only immutable identity columns are
 * indexed; mutable fields stay unindexed so single-row updates remain HOT.
 * The unique `chat_thread_id` index is the per-thread active-run lock.
 */
export const activeAgentRuns = pgTable(
  "active_agent_runs",
  {
    runId: uuid("run_id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    // Without a foreign key. Null for threadless runs; thread deletion
    // detaches it to null. The unique index makes this row the thread's active-run lock:
    // launch inserts it last, and a conflict means the thread is busy.
    chatThreadId: uuid("chat_thread_id"),
    lastHeartbeatAt: timestamp("last_heartbeat_at").notNull(),
    summary: text("summary"),
    summaryRevision: text("summary_revision"),
    nextAttemptAt: timestamp("next_attempt_at"),
    claimId: uuid("claim_id"),
    claimExpiresAt: timestamp("claim_expires_at"),
    // Retired: no reader or writer. Kept physically until the outgoing API
    // drains; a later release drops it.
    debugRun: boolean("debug_run"),
    /** Monotonic per-run built-in generation admissions started while active. */
    builtInStartedCount: integer("built_in_started_count").notNull().default(0),
    /** Immutable launch timestamp for ordering active indicators. */
    createdAt: timestamp("created_at").defaultNow().notNull(),
    // Runtime and terminal-transition columns (all nullable and unindexed to
    // preserve HOT updates).
    status: varchar("status", { length: 20 }),
    triggerSource: varchar("trigger_source", { length: 20 }),
    autonomyBudget: integer("autonomy_budget"),
    runnerCancellationMode: text(
      "runner_cancellation_mode",
    ).$type<RunnerCancellationMode>(),
    cancellationRecoveryCompleted: boolean("cancellation_recovery_completed"),
    // Retired: the Thread binding owns native session identity; telemetry
    // reads `launch_snapshot.framework`. No reader or writer remains. Dropped
    // in a later release.
    framework: varchar("framework", { length: 64 }),
    frameworkSessionId: varchar("framework_session_id", { length: 255 }),
    // Retired: callbacks and activity summaries read the request from the
    // Run's `input.prompt` chat event. Dropped in a later release.
    prompt: text("prompt"),
    storageMounts: jsonb("storage_mounts").$type<AgentRunStorageMounts>(),
    launchSnapshot: jsonb("launch_snapshot").$type<AgentRunLaunchSnapshot>(),
    sandboxId: varchar("sandbox_id", { length: 255 }),
    sandboxStartupPath: varchar("sandbox_startup_path", {
      length: 20,
    }).$type<SandboxStartupPath>(),
    runnerId: uuid("runner_id"),
    runnerHeartbeatGeneration: bigint("runner_heartbeat_generation", {
      mode: "number",
    }),
    runnerHostname: varchar("runner_hostname", { length: 255 }),
    runnerGroup: varchar("runner_group", { length: 255 }),
    startedAt: timestamp("started_at"),
    apiStartedAt: timestamp("api_started_at"),
    firstAssistantEventAcknowledgedAt: timestamp(
      "first_assistant_event_acknowledged_at",
    ),
    // Retired: never written; completion uses the Runner-reported sequence.
    // Dropped in a later release.
    lastEventSequence: integer("last_event_sequence"),
    // Retired with the completion result fallback: no reader or writer.
    // Dropped in a later release.
    latestResultSequence: integer("latest_result_sequence"),
    latestResultText: text("latest_result_text"),
    modelProvider: varchar("model_provider", { length: 100 }),
    modelProviderId: uuid("model_provider_id"),
    modelProviderCredentialScope: varchar("model_provider_credential_scope", {
      length: 20,
    }),
    selectedModel: varchar("selected_model", { length: 255 }),
    modelRuntimeProvider: varchar("model_runtime_provider", { length: 100 }),
    modelRuntimeModel: varchar("model_runtime_model", { length: 255 }),
    builtInModelKeyId: uuid("built_in_model_key_id"),
    selectedImageModel: varchar("selected_image_model", { length: 255 }),
  },
  (table) => {
    return [
      index("active_agent_runs_org_idx").on(table.orgId),
      index("active_agent_runs_user_idx").on(table.userId),
      uniqueIndex("active_agent_runs_chat_thread_unique").on(
        table.chatThreadId,
      ),
    ];
  },
);
