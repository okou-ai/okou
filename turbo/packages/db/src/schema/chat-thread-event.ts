import type { ReasoningEffort } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type {
  ModelSettings,
  ModelSettingsPatch,
} from "@okouai/db/jsonb-contracts/chat-model-settings";
import type { ChatThreadWorkspaceColumn } from "@okouai/db/jsonb-contracts/chat-thread";
import {
  bigint,
  boolean,
  check,
  index,
  jsonb,
  pgEnum,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uniqueIndex,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";
import type { ChatThreadServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import { sql } from "drizzle-orm";

export const chatThreadEventKind = pgEnum("chat_thread_event_kind", [
  "created",
  "renamed",
  "deleted",
  "pinned",
  "unpinned",
  "model_selection_updated",
  "service_tier_updated",
  "computer_use_host_updated",
  "sort_touched",
  "archived",
  "unarchived",
  "project_updated",
  "agent_reassigned",
  "workspace_updated",
]);

export type ChatThreadEventKind =
  (typeof chatThreadEventKind.enumValues)[number];

export const chatThreadEventSequences = pgTable(
  "chat_thread_event_sequences",
  {
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    lastSeqId: bigint("last_seq_id", { mode: "number" }).default(0).notNull(),
  },
  (table) => {
    return [
      primaryKey({ columns: [table.userId, table.orgId] }),
      index("chat_thread_event_sequences_org_idx").on(table.orgId),
    ];
  },
);

export const chatThreadEvents = pgTable(
  "chat_thread_events",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    /** Strictly increasing position within the owning user/org event stream. */
    seqId: bigint("seq_id", { mode: "number" }).notNull(),
    chatThreadId: uuid("chat_thread_id").notNull(),
    projectId: uuid("project_id"),
    kind: chatThreadEventKind("kind").notNull(),
    title: text("title"),
    pinOrder: text("pin_order"),
    /** Metadata-only sort_touched payload; NULL means no mute change. */
    muted: boolean("muted"),
    /** NULL leaves visibility unchanged; sort_touched carries policy updates. */
    hidden: boolean("hidden"),
    selectedModel: varchar("selected_model", { length: 255 }),
    /** Full map for created events. */
    modelSettings: jsonb("model_settings").$type<ModelSettings>(),
    /** One-model incremental update for model-selection events. */
    modelSettingsPatch: jsonb(
      "model_settings_patch",
    ).$type<ModelSettingsPatch>(),
    // SQL NULL is an omitted legacy field; "default" is an explicit reset.
    reasoningEffort: varchar("reasoning_effort", {
      length: 20,
    }).$type<ReasoningEffort | "default">(),
    // Immutable history can still hold the retired `ultrafast` tier.
    serviceTier: varchar("service_tier", {
      length: 20,
    }).$type<ChatThreadServiceTier | "ultrafast">(),
    /** Desktop workspace metadata for created and workspace_updated events. */
    workspace: jsonb("workspace").$type<ChatThreadWorkspaceColumn>(),
    computerUseHostId: uuid("computer_use_host_id"),
    cloudBrowserEnabled: boolean("cloud_browser_enabled")
      .default(false)
      .notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      check(
        "chat_thread_events_canonical_selection_check",
        sql`(${table.selectedModel} IS NULL OR (
          ${table.selectedModel} NOT IN ('okou-1.0', 'okou-1.0-pro', 'okou-1.0-max') AND ${table.selectedModel} NOT LIKE '@preset/%'
        )) AND (${table.kind} NOT IN ('created', 'model_selection_updated') OR ${table.selectedModel} IS NOT NULL)`,
      ),
      check(
        "chat_thread_events_selected_model_check",
        sql`${table.selectedModel} IS NULL OR char_length(${table.selectedModel}) > 0`,
      ),
      check(
        "chat_thread_events_workspace_check",
        sql`${table.workspace} IS NULL OR (jsonb_typeof(${table.workspace}) = 'object' AND jsonb_typeof(${table.workspace} -> 'connectionId') = 'string' AND jsonb_typeof(${table.workspace} -> 'path') = 'string' AND char_length(${table.workspace} ->> 'path') > 0)`,
      ),
      check(
        "chat_thread_events_computer_access_check",
        sql`NOT (${table.cloudBrowserEnabled} AND ${table.computerUseHostId} IS NOT NULL)`,
      ),
      index("idx_chat_thread_events_user_org_created").on(
        table.userId,
        table.orgId,
        table.createdAt,
        table.id,
      ),
      index("chat_thread_events_org_idx").on(table.orgId),
      index("idx_chat_thread_events_thread_created").on(
        table.chatThreadId,
        table.createdAt,
        table.id,
      ),
      uniqueIndex("chat_thread_events_user_org_seq_unique").on(
        table.userId,
        table.orgId,
        table.seqId,
      ),
    ];
  },
);
