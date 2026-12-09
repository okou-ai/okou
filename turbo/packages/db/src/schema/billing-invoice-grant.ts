import {
  bigint,
  boolean,
  index,
  pgTable,
  primaryKey,
  text,
  timestamp,
} from "drizzle-orm/pg-core";
import type { GetStartedQuestKey } from "@okouai/api-contracts/contracts/get-started";

/** Both accepted and declined invoices have a terminal outcome across Stripe redeliveries. */
export const billingPlanGrantReceipts = pgTable("billing_plan_grant_receipts", {
  invoiceId: text("invoice_id").primaryKey(),
  orgId: text("org_id").notNull(),
  applied: boolean("applied").notNull(),
});

/** A standalone plan's original receipt field survives replacement of its entitlement row. */
export const billingLegacyPlanInvoiceReferences = pgTable(
  "billing_legacy_plan_invoice_references",
  {
    orgId: text("org_id").notNull(),
    source: text("source").notNull(),
    metadataKey: text("metadata_key").notNull(),
    invoiceId: text("invoice_id").notNull(),
  },
  (t) => {
    return [
      primaryKey({
        name: "pk_billing_legacy_plan_invoice_refs",
        columns: [t.orgId, t.source, t.metadataKey],
      }),
    ];
  },
);

/** Deleted drafts remain as tombstones so a delayed creation cannot reopen an offer. */
export const billingTaskInvoiceOffers = pgTable(
  "billing_task_invoice_offers",
  {
    invoiceId: text("invoice_id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id"),
    questKey: text("quest_key").$type<GetStartedQuestKey>().notNull(),
    rewardKey: text("reward_key").notNull(),
    credits: bigint("credits", { mode: "number" }).notNull(),
    createdAt: timestamp("created_at").notNull(),
    updatedAt: timestamp("updated_at").notNull(),
    expiresAt: timestamp("expires_at"),
    withdrawn: boolean("withdrawn").notNull(),
  },
  (t) => {
    return [
      index("idx_billing_task_invoice_offer_scope").on(
        t.orgId,
        t.userId,
        t.questKey,
        t.createdAt,
      ),
    ];
  },
);
