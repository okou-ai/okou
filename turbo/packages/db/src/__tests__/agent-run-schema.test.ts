import { getTableConfig, PgDialect } from "drizzle-orm/pg-core";
import { describe, expect, it } from "vitest";

function foreignKeyReference(
  table: Parameters<typeof getTableConfig>[0],
  columnName: string,
) {
  const foreignKey = getTableConfig(table).foreignKeys.find((candidate) => {
    return candidate.reference().columns.some((column) => {
      return column.name === columnName;
    });
  });
  expect(foreignKey).toBeDefined();
  if (!foreignKey) {
    throw new Error(`Missing foreign key for ${columnName}`);
  }
  return { foreignKey, reference: foreignKey.reference() };
}

describe("agentRuns ownership", () => {
  it("resolves retained ownership foreign keys and the runtime projection from the root schema", async () => {
    const { schema } = await import("../index");
    const { agentRuns } = await import("../schema/agent-run");
    const { chatThreads } = await import("../schema/chat-thread");
    const { orgMembersMetadata } =
      await import("../schema/org-members-metadata");

    const { agentRuns: runtimeAgentRuns } =
      await import("../runtime/agent-run");
    const { billingRunAttribution: runtimeBillingRunAttribution } =
      await import("../runtime/billing-run-attribution");
    const { chatThreads: runtimeChatThreads } =
      await import("../runtime/chat-thread");
    const { chatResponseFeedback } =
      await import("../schema/chat-response-feedback");
    expect(schema.agentRuns).toBe(runtimeAgentRuns);
    expect(schema.billingRunAttribution).toBe(runtimeBillingRunAttribution);
    expect(schema).not.toHaveProperty("conversations");
    expect(runtimeAgentRuns).not.toHaveProperty("sessionId");
    expect(
      getTableConfig(chatResponseFeedback).foreignKeys.map((fk) => {
        return fk.reference().columns.map((column) => {
          return column.name;
        });
      }),
    ).toEqual([["thread_id"]]);
    const runtimeThread = foreignKeyReference(
      runtimeAgentRuns,
      "chat_thread_id",
    );
    expect(runtimeThread.foreignKey.onDelete).toBe("set null");
    expect(runtimeThread.reference.foreignTable).toBe(chatThreads);
    expect(runtimeThread.reference.foreignColumns).toEqual([chatThreads.id]);
    expect(schema.chatThreads).toBe(runtimeChatThreads);

    const chatThread = foreignKeyReference(agentRuns, "chat_thread_id");
    expect(chatThread.foreignKey.getName()).toBe(
      "agent_runs_chat_thread_id_chat_threads_id_fk",
    );
    expect(chatThread.foreignKey.onDelete).toBe("set null");
    expect(chatThread.reference.columns).toEqual([agentRuns.chatThreadId]);
    expect(chatThread.reference.foreignTable).toBe(chatThreads);
    expect(chatThread.reference.foreignColumns).toEqual([chatThreads.id]);

    const agentRunConfig = getTableConfig(agentRuns);
    expect(agentRuns.triggerSource.notNull).toBe(false);
    expect(agentRuns.triggerSource.hasDefault).toBe(false);
    expect(agentRuns.autonomyBudget.notNull).toBe(false);
    expect(agentRuns.autonomyBudget.hasDefault).toBe(false);
    expect(agentRuns.launchSnapshot.notNull).toBe(false);
    expect(agentRuns.launchSnapshot.hasDefault).toBe(false);
    expect(agentRuns.builtInModelKeyId.notNull).toBe(false);
    expect(agentRuns.builtInModelKeyId.hasDefault).toBe(false);
    expect(agentRuns.builtInModelKeyId.name).toBe("built_in_model_key_id");
    expect(agentRuns.runnerHostname.name).toBe("runner_hostname");
    expect(agentRuns.runnerHostname.getSQLType()).toBe("varchar(255)");
    expect(agentRuns.runnerHostname.notNull).toBe(false);
    expect(agentRuns.runnerHostname.hasDefault).toBe(false);
    for (const column of [
      agentRuns.selectedImageModel,
      orgMembersMetadata.selectedImageModel,
    ]) {
      expect(column.name).toBe("selected_image_model");
      expect(column.notNull).toBe(false);
      expect(column.hasDefault).toBe(false);
    }

    const metadataPresenceCheck = agentRunConfig.checks.find((check) => {
      return check.name === "agent_runs_metadata_presence_check";
    });
    expect(metadataPresenceCheck).toBeDefined();
    if (!metadataPresenceCheck) {
      throw new Error("Missing agent-run metadata-presence check");
    }
    const metadataPresenceSql = new PgDialect().sqlToQuery(
      metadataPresenceCheck.value,
    ).sql;
    const metadataColumns = [
      "trigger_source",
      "autonomy_budget",
      "model_provider",
      "model_provider_id",
      "model_provider_credential_scope",
      "selected_model",
      "model_runtime_provider",
      "model_runtime_model",
      "built_in_model_key_id",
      "selected_image_model",
      "chat_thread_id",
      "api_started_at",
      "first_assistant_event_acknowledged_at",
    ] as const;
    for (const column of metadataColumns) {
      expect(metadataPresenceSql).toContain(`"agent_runs"."${column}" IS NULL`);
    }
    expect(metadataPresenceSql.match(/ IS NULL/gu)).toHaveLength(13);
    expect(metadataPresenceSql.match(/ IS NOT NULL/gu)).toHaveLength(2);
    expect(metadataPresenceSql).toContain(
      '"agent_runs"."trigger_source" IS NOT NULL',
    );
    expect(metadataPresenceSql).toContain(
      '"agent_runs"."autonomy_budget" IS NOT NULL',
    );
    expect(
      agentRunConfig.checks.map((check) => {
        return check.name;
      }),
    ).toContain("agent_runs_autonomy_budget_check");

    const launchSnapshotCheck = agentRunConfig.checks.find((check) => {
      return check.name === "agent_runs_launch_snapshot_check";
    });
    expect(launchSnapshotCheck).toBeDefined();
    if (!launchSnapshotCheck) {
      throw new Error("Missing agent-run launch-snapshot check");
    }
    const launchSnapshotSql = new PgDialect().sqlToQuery(
      launchSnapshotCheck.value,
    ).sql;
    expect(launchSnapshotSql).toContain(
      '"agent_runs"."launch_snapshot" IS NULL',
    );
    expect(launchSnapshotSql).toContain("jsonb_typeof");
    expect(launchSnapshotSql).toContain("schemaVersion");
    expect(launchSnapshotSql).toContain("framework");
    expect(launchSnapshotSql).toContain("runnerProfile");
    expect(launchSnapshotSql).toContain("piMemoryGenerationEnabled");
    expect(launchSnapshotSql).toContain("'1'");
    expect(launchSnapshotSql).toContain("'2'");
    expect(launchSnapshotSql).toContain("'3'");
    expect(launchSnapshotSql).toContain("'boolean'");
    expect(launchSnapshotSql).toContain("'claude-code'");
    expect(launchSnapshotSql).toContain("'codex'");
    expect(launchSnapshotSql).toContain("'pi'");
    expect(launchSnapshotSql).toContain(">= 1");
    expect(launchSnapshotSql).toContain("<= 255");
  });
});

describe("activeAgentRuns runtime expansion", () => {
  it("mirrors all 28 runtime columns from agentRuns as nullable unindexed columns to preserve HOT updates", async () => {
    const { activeAgentRuns } = await import("../schema/active-agent-run");
    const { agentRuns } = await import("../schema/agent-run");

    const mirroredKeys = [
      "status",
      "triggerSource",
      "autonomyBudget",
      "runnerCancellationMode",
      "cancellationRecoveryCompleted",
      "framework",
      "frameworkSessionId",
      "prompt",
      "storageMounts",
      "launchSnapshot",
      "sandboxId",
      "sandboxStartupPath",
      "runnerId",
      "runnerHeartbeatGeneration",
      "runnerHostname",
      "runnerGroup",
      "startedAt",
      "apiStartedAt",
      "firstAssistantEventAcknowledgedAt",
      "lastEventSequence",
      "modelProvider",
      "modelProviderId",
      "modelProviderCredentialScope",
      "selectedModel",
      "modelRuntimeProvider",
      "modelRuntimeModel",
      "builtInModelKeyId",
      "selectedImageModel",
    ] as const;

    expect(mirroredKeys).toHaveLength(28);
    for (const key of mirroredKeys) {
      const activeColumn = activeAgentRuns[key];
      const runColumn = agentRuns[key];
      expect(activeColumn.name).toBe(runColumn.name);
      expect(activeColumn.getSQLType()).toBe(runColumn.getSQLType());
      expect(activeColumn.notNull).toBe(false);
      expect(activeColumn.hasDefault).toBe(false);
    }

    for (const omittedKey of [
      "modelUsageProvider",
      "legacyConversationHistoryHash",
      "completedAt",
      "failureReason",
      "result",
    ]) {
      expect(activeAgentRuns).not.toHaveProperty(omittedKey);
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
