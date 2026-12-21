import {
  bigint,
  boolean,
  integer,
  jsonb,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import type { SandboxIrohTransport } from "@okouai/db/jsonb-contracts/sandbox-node";
import { activeAgentRuns } from "./src/schema/active-agent-run";

// Drizzle Kit only. Keep the physical tables in generated schemas until
// the separate post-drain drop. Neither table is part of the runtime ORM.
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
  leaseId: text("pipe_id").notNull(),
  expiresAtSeconds: integer("pipe_exp").notNull(),
  irohTransport: jsonb("iroh_transport").$type<SandboxIrohTransport>(),
  claimed: boolean("claimed").notNull().default(false),
  leaseUntil: timestamp("lease_until").notNull(),
});

export const sandboxPorts = pgTable(
  "sandbox_ports",
  {
    runId: uuid("run_id")
      .notNull()
      .references(
        () => {
          return activeAgentRuns.runId;
        },
        { onDelete: "cascade" },
      ),
    port: integer("port").notNull(),
    nodeId: uuid("node_id").notNull(),
    runnerGeneration: bigint("runner_generation", { mode: "number" }).notNull(),
    runnerId: uuid("runner_id").notNull(),
    leaseId: text("pipe_id").notNull(),
    expiresAtSeconds: integer("pipe_exp").notNull(),
    irohTransport: jsonb("iroh_transport").$type<SandboxIrohTransport>(),
    claimed: boolean("claimed").notNull(),
    leaseUntil: timestamp("lease_until").notNull(),
  },
  (table) => {
    return [primaryKey({ columns: [table.runId, table.port] })];
  },
);
