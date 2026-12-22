import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  pgTable,
  primaryKey,
  text,
  timestamp,
} from "drizzle-orm/pg-core";

/**
 * System work has no synthetic user or organization. Keep the completed row
 * as the admission receipt. The key identifies a business operation across
 * deliveries and handler upgrades, independently of any Workflow instance.
 */
export const apiTasks = pgTable(
  "api_tasks",
  {
    kind: text("kind").notNull(),
    taskKey: text("task_key").notNull(),
    // Only resumable operations carry encrypted input. Erase it on settlement.
    encryptedInput: text("encrypted_input"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    // Before the first attempt this is the due time. During an attempt it is
    // the expiry of the owner's exclusive right to publish its result.
    availableAt: timestamp("available_at").defaultNow().notNull(),
    attempt: integer("attempt").default(0).notNull(),
    completedAt: timestamp("completed_at"),
    failedAt: timestamp("failed_at"),
  },
  (table) => {
    return [
      primaryKey({ columns: [table.kind, table.taskKey] }),
      index("idx_api_tasks_due")
        .on(table.kind, table.availableAt, table.taskKey)
        .where(sql`${table.completedAt} IS NULL AND ${table.failedAt} IS NULL`),
      check("api_tasks_attempt_check", sql`${table.attempt} >= 0`),
      check(
        "api_tasks_outcome_check",
        sql`(${table.completedAt} IS NULL AND ${table.failedAt} IS NULL)
          OR (${table.attempt} > 0 AND num_nonnulls(${table.completedAt}, ${table.failedAt}) = 1)`,
      ),
    ];
  },
);
