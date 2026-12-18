import { sql, type SQLWrapper } from "drizzle-orm";
import {
  boolean,
  integer,
  jsonb,
  text,
  timestamp,
  varchar,
} from "drizzle-orm/pg-core";
import type { OrgPlanEntitlementSourceMetadata } from "../jsonb-contracts/org-plan-entitlement";

/** Canonical columns shared by application and migration mappings. */
export function orgPlanEntitlementColumns() {
  return {
    orgId: text("org_id").primaryKey(),
    planKey: text("plan_key").notNull(),
    planRank: integer("plan_rank").notNull(),
    source: varchar("source", { length: 50 }).notNull(),
    status: varchar("status", { length: 30 }).notNull().default("active"),
    baseConcurrencyLimit: integer("base_concurrency_limit")
      .notNull()
      .default(0),
    canBuyConcurrency: boolean("can_buy_concurrency").notNull().default(false),
    canBuyCredits: boolean("can_buy_credits").notNull().default(false),
    showUsagePack: boolean("show_usage_pack").notNull().default(false),
    autoRechargeAllowed: boolean("auto_recharge_allowed")
      .notNull()
      .default(false),
    restrictedBuiltInModels: boolean("restricted_built_in_models").notNull(),
    workflowWebhookTriggerAllowed: boolean("workflow_webhook_trigger_allowed")
      .notNull()
      .default(false),
    computerLimit: integer("computer_limit").notNull().default(1),
    reverificationAllowed: boolean("reverification_allowed")
      .notNull()
      .default(false),
    computerAccessLimitAllowed: boolean("computer_access_limit_allowed")
      .notNull()
      .default(false),
    cn2RelayAllowed: boolean("cn2_relay_allowed").notNull().default(false),
    // Applies only while this workspace is Free, including after a downgrade.
    freeMemberLimit: integer("free_member_limit").notNull().default(3),
    // Preserve any pre-existing Clerk limit when releasing the Free policy.
    clerkMemberLimitBeforeFree: integer("clerk_member_limit_before_free"),
    // A positive value is the confirmed Free policy. Zero means released to paid, -1 means Clerk confirmed the organization is gone.
    clerkSyncedFreeMemberLimit: integer("clerk_synced_free_member_limit"),
    // Outstanding native write, retained across plan changes and lost responses.
    clerkMemberLimitWriteTarget: integer("clerk_member_limit_write_target"),
    clerkMemberLimitAttemptedAt: timestamp("clerk_member_limit_attempted_at"),
    audioLifetimeLimit: integer("audio_lifetime_limit"),
    audioDailyRateLimit: integer("audio_daily_rate_limit").notNull().default(0),
    audioDailyDurationSeconds: integer("audio_daily_duration_seconds")
      .notNull()
      .default(0),
    stripeSubscriptionId: text("stripe_subscription_id"),
    stripeProductId: text("stripe_product_id"),
    stripePriceId: text("stripe_price_id"),
    currentPeriodStart: timestamp("current_period_start"),
    currentPeriodEnd: timestamp("current_period_end"),
    cancelAt: timestamp("cancel_at"),
    expiresAt: timestamp("expires_at"),
    metadataVersion: text("metadata_version").notNull().default("1"),
    metadataHash: text("metadata_hash"),
    sourceMetadata: jsonb("source_metadata")
      .$type<OrgPlanEntitlementSourceMetadata>()
      .notNull()
      .default({}),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}

// Shared with the partial index used by the billing reconciliation sweep.
export function pendingClerkMemberLimit(table: {
  planKey: SQLWrapper;
  freeMemberLimit: SQLWrapper;
  clerkMemberLimitBeforeFree: SQLWrapper;
  clerkSyncedFreeMemberLimit: SQLWrapper;
}) {
  return sql`${table.clerkSyncedFreeMemberLimit} IS DISTINCT FROM -1 AND CASE WHEN ${table.planKey} = 'limited-free-1'
          THEN ${table.clerkSyncedFreeMemberLimit} IS DISTINCT FROM ${table.freeMemberLimit}
          ELSE ${table.clerkMemberLimitBeforeFree} IS NOT NULL
            AND ${table.clerkSyncedFreeMemberLimit} IS DISTINCT FROM 0 END`;
}
