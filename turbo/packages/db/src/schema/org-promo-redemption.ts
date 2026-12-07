import { pgTable, text, timestamp, uniqueIndex } from "drizzle-orm/pg-core";

/** Stripe Checkout sessions reserved by the retired one-time campaign flow. */
export const orgPromoRedemption = pgTable(
  "org_promo_redemption",
  {
    orgId: text("org_id").notNull(),
    campaignKey: text("campaign_key").notNull(),
    stripeSessionId: text("stripe_session_id").notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      uniqueIndex("uq_org_promo_redemption").on(table.orgId, table.campaignKey),
    ];
  },
);
