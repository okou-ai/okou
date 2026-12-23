import { sql } from "drizzle-orm";
import {
  check,
  index,
  jsonb,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";

import type {
  ModelProviderSubscriptionUsageCache,
  SharedSubscriptionUsage,
} from "../jsonb-contracts/model-provider-account";
import { modelProviderAccountColumns } from "../columns/model-provider-account";

/**
 * Concrete personal subscription credentials attached to one member-owned
 * `model_providers` row.
 */
export const modelProviderAccounts = pgTable(
  "model_provider_accounts",
  {
    ...modelProviderAccountColumns(),
    // Physical columns for outgoing builds only. Drop separately in #58941.
    subscriptionResetPeriod: varchar("subscription_reset_period", {
      length: 64,
    }),
    subscriptionNextResetAt: timestamp("subscription_next_reset_at"),
    subscriptionUsageCache: jsonb(
      "subscription_usage_cache",
    ).$type<ModelProviderSubscriptionUsageCache>(),
    subscriptionUsageCachedAt: timestamp("subscription_usage_cached_at"),
  },
  (table) => {
    return [
      index("idx_model_provider_accounts_provider").on(table.modelProviderId),
      index("idx_model_provider_accounts_owner_type").on(
        table.orgId,
        table.userId,
        table.type,
      ),
      uniqueIndex("idx_model_provider_accounts_one_active")
        .on(table.modelProviderId)
        .where(sql`${table.isActive} = true`),
      // NULL identities stay distinct; connections merge by upstream identity.
      uniqueIndex("idx_model_provider_accounts_provider_identity").on(
        table.modelProviderId,
        table.externalAccountId,
      ),
    ];
  },
);

export const modelProviderSubscriptionUsage = pgTable(
  "model_provider_subscription_usage",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    type: varchar("type", { length: 50 }).notNull(),
    externalAccountId: varchar("external_account_id", { length: 255 }),
    bindingId: uuid("binding_id").references(
      () => {
        return modelProviderAccounts.id;
      },
      { onDelete: "cascade" },
    ),
    subscriptionUsageCache: jsonb("subscription_usage_cache")
      .$type<SharedSubscriptionUsage>()
      .notNull(),
    subscriptionUsageCachedAt: timestamp("subscription_usage_cached_at"),
    subscriptionResetPeriod: varchar("subscription_reset_period", {
      length: 64,
    }),
    subscriptionNextResetAt: timestamp("subscription_next_reset_at"),
    invalidatedAt: timestamp("invalidated_at"),
  },
  (table) => {
    return [
      uniqueIndex("idx_subscription_usage_external").on(
        table.type,
        table.externalAccountId,
      ),
      uniqueIndex("idx_subscription_usage_binding").on(table.bindingId),
      check(
        "subscription_usage_one_identity",
        sql`num_nonnulls(${table.externalAccountId}, ${table.bindingId}) = 1 AND btrim(${table.externalAccountId}) <> ''`,
      ),
    ];
  },
);

export const modelProviderAccountSecrets = pgTable(
  "model_provider_account_secrets",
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
    name: varchar("name", { length: 255 }).notNull(),
    encryptedValue: text("encrypted_value").notNull(),
    description: text("description"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("idx_model_provider_account_secrets_account_name").on(
        table.modelProviderAccountId,
        table.name,
      ),
    ];
  },
);
