import { sql } from "drizzle-orm";
import {
  bigint,
  check,
  index,
  pgTable,
  text,
  timestamp,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";

/** Hourly fragments of finalized usage, regrouped by product readers. */
export const usageEventHourlyRollup = pgTable(
  "usage_event_hourly_rollup",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    processedHour: timestamp("processed_hour").notNull(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    threadId: uuid("thread_id"),
    kind: varchar("kind", { length: 30 }).notNull(),
    provider: text("provider").notNull(),
    category: varchar("category", { length: 100 }).notNull(),
    quantity: bigint("quantity", { mode: "number" }).notNull(),
    creditsCharged: bigint("credits_charged", { mode: "number" }).notNull(),
  },
  (table) => {
    return [
      index("idx_usage_event_hourly_rollup_org_hour").on(
        table.orgId,
        table.processedHour,
      ),
      index("idx_usage_event_hourly_rollup_thread_id")
        .on(table.threadId)
        .where(sql`${table.threadId} IS NOT NULL`),
      index("idx_usage_event_hourly_rollup_user_id").on(table.userId),
      check(
        "chk_usage_event_hourly_rollup_processed_hour",
        sql`${table.processedHour} = date_trunc('hour', ${table.processedHour})`,
      ),
      check(
        "chk_usage_event_hourly_rollup_quantity",
        sql`${table.quantity} >= 0`,
      ),
      check(
        "chk_usage_event_hourly_rollup_credits_charged",
        sql`${table.creditsCharged} >= 0`,
      ),
    ];
  },
);
