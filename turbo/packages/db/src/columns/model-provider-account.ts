import {
  boolean,
  jsonb,
  text,
  timestamp,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";
import type { SubscriptionCredentialState } from "../jsonb-contracts/model-provider-account";
import { modelProviders } from "../schema/model-provider";

export function modelProviderAccountColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    modelProviderId: uuid("model_provider_id")
      .notNull()
      .references(
        () => {
          return modelProviders.id;
        },
        { onDelete: "cascade" },
      ),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    type: varchar("type", { length: 50 }).notNull(),
    authMethod: varchar("auth_method", { length: 50 }),
    isActive: boolean("is_active").notNull().default(false),
    disconnectedAt: timestamp("disconnected_at"),
    // Only the grant that last connected this account may cancel its binding.
    atomGrantId: uuid("atom_grant_id"),
    externalAccountId: varchar("external_account_id", { length: 255 }),
    accountEmail: varchar("account_email", { length: 320 }),
    workspaceName: varchar("workspace_name", { length: 255 }),
    hideAccountIdentity: boolean("hide_account_identity")
      .notNull()
      .default(false),
    planType: varchar("plan_type", { length: 32 }),
    tokenExpiresAt: timestamp("token_expires_at"),
    needsReconnect: boolean("needs_reconnect").notNull().default(false),
    lastRefreshErrorCode: varchar("last_refresh_error_code", { length: 64 }),
    // This existing JSONB column now holds only the binding's own observations.
    subscriptionUsageCache: jsonb(
      "subscription_usage_cache",
    ).$type<SubscriptionCredentialState>(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}
