import { sql } from "drizzle-orm";
import {
  check,
  foreignKey,
  index,
  jsonb,
  pgTable,
  smallint,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import type {
  ActionArguments,
  ActionDialog,
  ActionPresentation,
  ActionResult,
} from "@okouai/db/jsonb-contracts/chat-action-request";
import { chatThreads } from "./chat-thread";

export const chatActionRequests = pgTable(
  "chat_action_requests",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    chatThreadId: uuid("chat_thread_id"),
    sourceInputEventId: uuid("source_input_event_id"),
    actionType: text("action_type").notNull(),
    schemaVersion: smallint("schema_version").notNull().default(1),
    arguments: jsonb("arguments").$type<ActionArguments>().notNull(),
    dialog: jsonb("dialog").$type<ActionDialog>().notNull(),
    presentation: jsonb("presentation").$type<ActionPresentation>(),
    resumeOn: text("resume_on")
      .$type<"approved" | "decided" | "explicit" | "never">()
      .notNull(),
    resumePrompt: text("resume_prompt"),
    openedAt: timestamp("opened_at", { withTimezone: true }),
    providerAttemptId: uuid("provider_attempt_id").unique(),
    continuationEventId: uuid("continuation_event_id").unique(),
    createdAt: timestamp("created_at", { withTimezone: true })
      .defaultNow()
      .notNull(),
    expiresAt: timestamp("expires_at", { withTimezone: true }).notNull(),
    resolvedAt: timestamp("resolved_at", { withTimezone: true }),
    outcome: text("outcome").$type<
      "approved" | "denied" | "completed" | "cancelled"
    >(),
    result: jsonb("result").$type<ActionResult>(),
  },
  (t) => {
    return [
      foreignKey({
        columns: [t.chatThreadId, t.userId],
        foreignColumns: [chatThreads.id, chatThreads.userId],
      }).onDelete("cascade"),
      index("chat_action_requests_opened_idx")
        .on(t.actionType, t.expiresAt)
        .where(sql`${t.openedAt} IS NOT NULL AND ${t.outcome} IS NULL`),
      index("chat_action_requests_owner_idx").on(
        t.orgId,
        t.userId,
        t.actionType,
        t.createdAt,
      ),
      index("chat_action_requests_thread_idx").on(t.chatThreadId),
      index("chat_action_requests_created_at_idx").on(t.createdAt),
      check(
        "action_shape",
        sql`${t.actionType} <> '' AND ${t.schemaVersion} > 0 AND jsonb_typeof(${t.arguments})='object' AND jsonb_typeof(${t.dialog})='object'`,
      ),
      check(
        "action_lifetime",
        sql`${t.expiresAt} > ${t.createdAt} AND (${t.resolvedAt} IS NULL OR ${t.resolvedAt} >= ${t.createdAt})`,
      ),
      check(
        "action_origin",
        sql`(${t.chatThreadId} IS NULL) = (${t.sourceInputEventId} IS NULL) AND ${t.resumeOn} IN ('approved','decided','explicit','never') AND (${t.resumeOn}='never' OR ${t.chatThreadId} IS NOT NULL) AND (${t.resumeOn}<>'never' OR ${t.resumePrompt} IS NULL)`,
      ),
      check(
        "action_resolution",
        sql`(${t.resolvedAt} IS NULL) = (${t.outcome} IS NULL) AND (${t.result} IS NULL) = (${t.outcome} IS NULL) AND ${t.outcome} IN ('approved','denied','completed','cancelled') AND jsonb_typeof(${t.result})='object'`,
      ),
      check(
        "action_continuation",
        sql`CASE WHEN ${t.outcome} IS NULL OR ${t.outcome} = 'cancelled' OR ${t.resumeOn}='never' THEN ${t.continuationEventId} IS NULL WHEN ${t.resumeOn}='explicit' THEN ${t.outcome}='approved' OR ${t.continuationEventId} IS NULL WHEN ${t.resumeOn}='decided' OR ${t.outcome} IN ('approved','completed') THEN ${t.continuationEventId} IS NOT NULL ELSE ${t.continuationEventId} IS NULL END`,
      ),
    ];
  },
);
