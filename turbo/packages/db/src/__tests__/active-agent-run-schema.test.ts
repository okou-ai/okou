import { getTableConfig } from "drizzle-orm/pg-core";
import { describe, expect, it } from "vitest";

describe("Run ownership", () => {
  it("resolves retained ownership foreign keys and the runtime projection from the root schema", async () => {
    const { schema } = await import("../index");
    const { orgMembersMetadata } =
      await import("../schema/org-members-metadata");
    const { chatThreads: runtimeChatThreads } =
      await import("../runtime/chat-thread");
    const { chatResponseFeedback } =
      await import("../schema/chat-response-feedback");
    expect(
      getTableConfig(chatResponseFeedback).foreignKeys.map((fk) => {
        return fk.reference().columns.map((column) => {
          return column.name;
        });
      }),
    ).toEqual([["thread_id"]]);
    expect(schema.chatThreads).toBe(runtimeChatThreads);

    const selectedImageModel = orgMembersMetadata.selectedImageModel;
    expect(selectedImageModel.name).toBe("selected_image_model");
    expect(selectedImageModel.notNull).toBe(false);
    expect(selectedImageModel.hasDefault).toBe(false);
  });
});

describe("activeAgentRuns runtime columns", () => {
  it("keeps all 28 runtime columns nullable and unindexed to preserve HOT updates", async () => {
    const { activeAgentRuns } = await import("../schema/active-agent-run");

    const runtimeColumns = [
      ["status", "status", "varchar(20)"],
      ["triggerSource", "trigger_source", "varchar(20)"],
      ["autonomyBudget", "autonomy_budget", "integer"],
      ["runnerCancellationMode", "runner_cancellation_mode", "text"],
      [
        "cancellationRecoveryCompleted",
        "cancellation_recovery_completed",
        "boolean",
      ],
      ["framework", "framework", "varchar(64)"],
      ["frameworkSessionId", "framework_session_id", "varchar(255)"],
      ["prompt", "prompt", "text"],
      ["storageMounts", "storage_mounts", "jsonb"],
      ["launchSnapshot", "launch_snapshot", "jsonb"],
      ["sandboxId", "sandbox_id", "varchar(255)"],
      ["sandboxStartupPath", "sandbox_startup_path", "varchar(20)"],
      ["runnerId", "runner_id", "uuid"],
      ["runnerHeartbeatGeneration", "runner_heartbeat_generation", "bigint"],
      ["runnerHostname", "runner_hostname", "varchar(255)"],
      ["runnerGroup", "runner_group", "varchar(255)"],
      ["startedAt", "started_at", "timestamp"],
      ["apiStartedAt", "api_started_at", "timestamp"],
      [
        "firstAssistantEventAcknowledgedAt",
        "first_assistant_event_acknowledged_at",
        "timestamp",
      ],
      ["lastEventSequence", "last_event_sequence", "integer"],
      ["modelProvider", "model_provider", "varchar(100)"],
      ["modelProviderId", "model_provider_id", "uuid"],
      [
        "modelProviderCredentialScope",
        "model_provider_credential_scope",
        "varchar(20)",
      ],
      ["selectedModel", "selected_model", "varchar(255)"],
      ["modelRuntimeProvider", "model_runtime_provider", "varchar(100)"],
      ["modelRuntimeModel", "model_runtime_model", "varchar(255)"],
      ["builtInModelKeyId", "built_in_model_key_id", "uuid"],
      ["selectedImageModel", "selected_image_model", "varchar(255)"],
    ] as const;

    expect(runtimeColumns).toHaveLength(28);
    for (const [key, name, sqlType] of runtimeColumns) {
      const column = activeAgentRuns[key];
      expect(column.name).toBe(name);
      expect(column.getSQLType()).toBe(sqlType);
      expect(column.notNull).toBe(false);
      expect(column.hasDefault).toBe(false);
    }

    const activeConfig = getTableConfig(activeAgentRuns);
    expect(
      activeConfig.indexes.map((idx) => {
        return idx.config.name;
      }),
    ).toEqual([
      "active_agent_runs_org_idx",
      "active_agent_runs_user_idx",
      "active_agent_runs_chat_thread_unique",
    ]);
    expect(activeConfig.checks).toEqual([]);
  });
});
