import type { ProactiveTask } from "@okouai/api-contracts/contracts/proactive";
import { sql } from "drizzle-orm";
import {
  boolean,
  check,
  index,
  integer,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import { chatThreads } from "./chat-thread";

function scheduleColumns() {
  return {
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    task: text("task").$type<ProactiveTask>().notNull(),
    intendedEnabled: boolean("intended_enabled").notNull(),
    // An opted-in member can be paused, awaiting installation or in flight.
    enabled: boolean("enabled").notNull(),
    timezone: text("timezone"),
    nextRunAt: timestamp("next_run_at"),
    lastRunAt: timestamp("last_run_at"),
    lastRunId: uuid("last_run_id"),
    consecutiveFailures: integer("consecutive_failures").notNull(),
    reconciliationStatus: text("reconciliation_status"),
    deferredAnchorAt: timestamp("deferred_anchor_at"),
    deferredUntil: timestamp("deferred_until"),
    deferredReason: text("deferred_reason"),
  };
}

/** Independent destination for the built-in tasks. No Workflow owns these rows. */
export const proactiveSchedules = pgTable(
  "proactive_schedules",
  {
    ...scheduleColumns(),
    // Changes to the member's choice invalidate only occurrences that have not started.
    preferenceRevision: integer("preference_revision").default(0).notNull(),
    chatThreadId: uuid("chat_thread_id").references(
      () => {
        return chatThreads.id;
      },
      {
        onDelete: "set null",
      },
    ),
  },
  (table) => {
    return [
      primaryKey({ columns: [table.orgId, table.userId, table.task] }),
      check(
        "chk_proactive_schedule_task",
        sql`${table.task} IN ('morning-brief', 'suggestions', 'learning', 'reflection')`,
      ),
      index("idx_proactive_schedules_due")
        .on(table.nextRunAt)
        .where(sql`${table.enabled} AND ${table.nextRunAt} IS NOT NULL`),
      index("idx_proactive_schedules_user").on(table.userId),
      index("idx_proactive_schedules_thread")
        .on(table.chatThreadId)
        .where(sql`${table.chatThreadId} IS NOT NULL`),
    ];
  },
);

/** The original time, input identity and Run receipt survive preference changes. */
export const proactiveOccurrences = pgTable(
  "proactive_occurrences",
  {
    id: uuid("id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    task: text("task").$type<ProactiveTask>().notNull(),
    scheduledAt: timestamp("scheduled_at").notNull(),
    preferenceRevision: integer("preference_revision").notNull(),
    chatThreadId: uuid("chat_thread_id").notNull(),
    runId: uuid("run_id"),
    suggestionsEnabled: boolean("suggestions_enabled"),
    cardDeliveryEnabled: boolean("card_delivery_enabled"),
    settledAt: timestamp("settled_at"),
  },
  (table) => {
    return [
      check(
        "chk_proactive_occurrence_task",
        sql`${table.task} IN ('morning-brief','suggestions','learning', 'reflection')`,
      ),
      index("idx_proactive_occurrence_thread").on(table.chatThreadId),
      uniqueIndex("uq_proactive_occurrence_slot").on(
        table.orgId,
        table.userId,
        table.task,
        table.scheduledAt,
      ),
      uniqueIndex("uq_proactive_occurrence_run")
        .on(table.runId)
        .where(sql`${table.runId} IS NOT NULL`),
      uniqueIndex("uq_proactive_occurrence_outstanding")
        .on(table.orgId, table.userId, table.task)
        .where(sql`${table.settledAt} IS NULL`),
    ];
  },
);

export const memberReflections = pgTable(
  "member_reflections",
  {
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    content: text("content").notNull(),
    lastUpdatedAt: timestamp("last_updated_at").notNull(),
  },
  (table) => {
    return [primaryKey({ columns: [table.orgId, table.userId] })];
  },
);
