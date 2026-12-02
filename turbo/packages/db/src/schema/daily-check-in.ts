import { sql } from "drizzle-orm";
import {
  bigserial,
  check,
  date,
  index,
  pgTable,
  text,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";

/** The first authenticated click owns the UTC day across all of a user's workspaces. */
export const dailyCheckIns = pgTable(
  "daily_check_ins",
  {
    id: bigserial("id", { mode: "number" }).primaryKey(),
    requestId: uuid("request_id").notNull(),
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    utcDay: date("utc_day").notNull(),
    source: text("source").$type<"legacy" | "app">().notNull(),
  },
  (t) => {
    return [
      uniqueIndex("uq_daily_check_ins_user_day").on(t.userId, t.utcDay),
      index("idx_daily_check_ins_source_id").on(t.source, t.id),
      check(
        "daily_check_ins_source_check",
        sql`${t.source} IN ('app', 'legacy')`,
      ),
    ];
  },
);
