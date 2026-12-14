import {
  bigint,
  boolean,
  integer,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import { activeAgentRuns } from "./active-agent-run";

/**
 * One pending relay per live sandbox. Neither role signature is persisted.
 * Completion removes the lease with the Run. A new publisher cannot take
 * over an existing publisher's address or extend its lease.
 */
export const sandboxNodes = pgTable("sandbox_nodes", {
  runId: uuid("run_id")
    .primaryKey()
    .references(
      () => {
        return activeAgentRuns.runId;
      },
      { onDelete: "cascade" },
    ),
  nodeId: uuid("node_id").notNull(),
  runnerGeneration: bigint("runner_generation", { mode: "number" }).notNull(),
  runnerId: uuid("runner_id").notNull(),
  targets: text("targets").array().notNull(),
  pipeId: text("pipe_id").notNull(),
  pipeExp: integer("pipe_exp").notNull(),
  claimed: boolean("claimed").notNull().default(false),
  leaseUntil: timestamp("lease_until").notNull(),
});
