import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

/**
 * One duration and credit estimate shown for an Okou Auto artifact Run.
 *
 * The row records exactly what the user was shown and which parameter version
 * produced it, so later reconciliation can compare it with the settled Run.
 */
export const runEstimates = pgTable(
  "run_estimates",
  {
    runId: uuid("run_id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    chatThreadId: uuid("chat_thread_id").notNull(),
    paramsVersion: text("params_version").notNull(),
    kind: text("kind").notNull(),
    pages: integer("pages"),
    images: integer("images").notNull(),
    estimatedSeconds: integer("estimated_seconds").notNull(),
    estimatedCredits: integer("estimated_credits").notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("idx_run_estimates_chat_thread").on(table.chatThreadId),
      check(
        "run_estimates_kind_check",
        sql`${table.kind} IN ('presentation', 'document', 'report', 'website', 'image')`,
      ),
      check(
        "run_estimates_non_negative_check",
        sql`${table.images} >= 0 AND ${table.estimatedSeconds} > 0 AND ${table.estimatedCredits} >= 0 AND (${table.pages} IS NULL OR ${table.pages} > 0)`,
      ),
    ];
  },
);
