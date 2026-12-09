import { sql } from "drizzle-orm";
import {
  index,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";

import { modelProviderAccounts } from "./model-provider-account";

export type SubscriptionUsageQueryStatus =
  "pending" | "running" | "completed" | "failed";

/**
 * Queued subscription quota queries executed out-of-band by the minute cron
 * against the official provider CLIs inside the Cloudflare Containers probe
 * worker. Enqueued only when a usage read observes missing/stale cache or an
 * explicit refresh request.
 */
export const subscriptionUsageQueries = pgTable(
  "subscription_usage_queries",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    modelProviderAccountId: uuid("model_provider_account_id")
      .notNull()
      .references(
        () => {
          return modelProviderAccounts.id;
        },
        { onDelete: "cascade" },
      ),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    providerType: varchar("provider_type", { length: 50 }).notNull(),
    status: varchar("status", { length: 20 })
      .$type<SubscriptionUsageQueryStatus>()
      .notNull()
      .default("pending"),
    errorMessage: text("error_message"),
    requestedAt: timestamp("requested_at").defaultNow().notNull(),
    startedAt: timestamp("started_at"),
    finishedAt: timestamp("finished_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("idx_subscription_usage_queries_one_active")
        .on(table.modelProviderAccountId)
        .where(sql`${table.status} IN ('pending', 'running')`),
      index("idx_subscription_usage_queries_status_requested").on(
        table.status,
        table.requestedAt,
      ),
    ];
  },
);

export type SubscriptionUsageQuery =
  typeof subscriptionUsageQueries.$inferSelect;
export type NewSubscriptionUsageQuery =
  typeof subscriptionUsageQueries.$inferInsert;
