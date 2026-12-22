import {
  bigint,
  index,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

/** Issued at trusted firewall authorization. Must outlive the active Run. */
export const dataRouterBillingRuns = pgTable("data_router_billing_runs", {
  runId: uuid("run_id").primaryKey(),
  // The first authorization fixes the protocol. NULL pins a legacy Run.
  billingRef: uuid("billing_ref").unique(),
  orgId: text("org_id").notNull(),
  userId: text("user_id").notNull(),
  threadId: uuid("thread_id"),
});

/** Durable receipt identity survives usage-event rollup. Legacy registrations have no ref. */
export const dataRouterRequests = pgTable(
  "data_router_requests",
  {
    requestId: uuid("request_id").primaryKey(),
    runId: uuid("run_id").notNull(),
    orgId: text("org_id"),
    userId: text("user_id"),
    billingRef: uuid("billing_ref"),
    // NULL is unresolved. A positive value commits together with usage_event.
    credits: bigint("credits", { mode: "number" }),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("idx_data_router_requests_run").on(table.runId),
      index("idx_data_router_requests_owner_created").on(
        table.orgId,
        table.userId,
        table.createdAt.desc(),
      ),
    ];
  },
);
