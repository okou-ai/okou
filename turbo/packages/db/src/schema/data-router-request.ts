import { index, pgTable, text, timestamp, uuid } from "drizzle-orm/pg-core";

/** Run-local correlation only. Final prices and execution state belong to Router. */
export const dataRouterRequests = pgTable(
  "data_router_requests",
  {
    requestId: uuid("request_id").primaryKey(),
    runId: uuid("run_id").notNull(),
    orgId: text("org_id"),
    userId: text("user_id"),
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
