import type { AgentRunCallbackPayload } from "@okouai/db/jsonb-contracts/agent-run-callback";
import {
  integer,
  jsonb,
  text,
  timestamp,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";

/** Canonical callback columns shared by application and migration mappings. */
export function agentRunCallbackColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    runId: uuid("run_id").notNull(),
    internalKind: varchar("internal_kind", { length: 64 }),
    // Arbitrary JSON payload to include in callback (e.g., Slack context)
    payload: jsonb("payload").$type<AgentRunCallbackPayload>(),
    // pending | delivered | failed
    status: varchar("status", { length: 20 }).notNull().default("pending"),
    attempts: integer("attempts").notNull().default(0),
    lastAttemptAt: timestamp("last_attempt_at"),
    lastError: text("last_error"),
    deliveredAt: timestamp("delivered_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  };
}
