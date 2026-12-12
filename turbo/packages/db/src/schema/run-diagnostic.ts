import { index, jsonb, pgTable, timestamp, uuid } from "drizzle-orm/pg-core";
import type { RunDiagnosticPayload } from "@okouai/db/jsonb-contracts/run-diagnostic";
import { chatThreads } from "./chat-thread";

export const runDiagnostics = pgTable(
  "run_diagnostics",
  {
    runId: uuid("run_id").primaryKey(),
    threadId: uuid("thread_id")
      .notNull()
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      ),
    completedAt: timestamp("completed_at").notNull(),
    payload: jsonb("payload").$type<RunDiagnosticPayload>().notNull(),
  },
  (table) => {
    return [
      index("run_diagnostics_completed_idx").on(table.completedAt, table.runId),
      index("run_diagnostics_thread_idx").on(table.threadId),
    ];
  },
);
