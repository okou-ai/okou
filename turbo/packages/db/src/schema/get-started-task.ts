import type { GetStartedTaskEvent } from "@okouai/db/jsonb-contracts/get-started-task";
import type { GetStartedQuestKey } from "@okouai/api-contracts/contracts/get-started";
import { sql } from "drizzle-orm";
import {
  bigint,
  bigserial,
  boolean,
  check,
  index,
  jsonb,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";

/** Durable product facts. Reading progress requires no campaign service or financial records. */
export const getStartedTaskFacts = pgTable(
  "get_started_task_facts",
  {
    sequence: bigserial("sequence", { mode: "number" }).primaryKey(),
    id: uuid("id").notNull(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    source: text("source")
      .$type<"app" | "legacy" | "history">()
      .notNull()
      .default("app"),
    input: jsonb("input").$type<GetStartedTaskEvent>().notNull(),
  },
  (t) => {
    return [
      uniqueIndex("uq_get_started_task_event").on(t.id),
      index("idx_get_started_task_user").on(t.userId),
      index("idx_get_started_task_org").on(t.orgId),
      index("idx_get_started_task_progress_user")
        .on(sql`(${t.input}->>'type')`, t.userId)
        .where(
          sql`${t.input}->>'type' in ('connector.oauth-authorized', 'workflow.run-completed', 'invitation.accepted', 'imessage.identity-linked', 'slack.oauth-authorized')`,
        ),
      index("idx_get_started_task_progress_slack")
        .on(t.orgId)
        .where(sql`${t.input}->>'type' = 'slack.oauth-authorized'`),
      check(
        "get_started_task_source_check",
        sql`${t.source} IN ('app','legacy','history')`,
      ),
    ];
  },
);

/** Read model of task credits posted by the signed Stripe paid-invoice handler. */
export const getStartedTaskPayments = pgTable(
  "get_started_task_payments",
  {
    id: uuid("id").primaryKey(),
    invoiceId: text("invoice_id").notNull(),
    rewardKey: text("reward_key").notNull(),
    sourceEventId: uuid("source_event_id"),
    questKey: text("quest_key").$type<GetStartedQuestKey>().notNull(),
    orgId: text("org_id").notNull(),
    beneficiaryUserId: text("beneficiary_user_id"),
    credits: bigint("credits", { mode: "number" }).notNull(),
    grantedAt: timestamp("granted_at").notNull(),
    expiresAt: timestamp("expires_at").notNull(),
  },
  (t) => {
    return [
      uniqueIndex("uq_get_started_task_invoice").on(t.invoiceId),
      uniqueIndex("uq_get_started_task_reward").on(t.rewardKey),
      index("idx_get_started_payment_user").on(t.beneficiaryUserId),
      index("idx_get_started_payment_org").on(t.orgId),
    ];
  },
);

/** A bounded primary-key sweep copies previously acknowledged source facts into the local read model. */
export const getStartedTaskArchive = pgTable(
  "get_started_task_archive",
  {
    singleton: boolean("singleton").primaryKey().default(true),
    afterId: uuid("after_id"),
    availableAt: timestamp("available_at").notNull().defaultNow(),
  },
  (t) => {
    return [check("get_started_task_archive_singleton", sql`${t.singleton}`)];
  },
);
