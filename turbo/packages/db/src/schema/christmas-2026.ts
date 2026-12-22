import { sql } from "drizzle-orm";
import {
  bigserial,
  check,
  index,
  integer,
  pgTable,
  uniqueIndex,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

// A reservation is never a completion. Only the runner acceptance path sets runId.
export const christmasLaunches = pgTable(
  "christmas_2026_launches",
  {
    eventId: uuid("event_id").primaryKey(),
    threadId: uuid("thread_id").notNull().unique(),
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    task: integer("task").notNull(),
    reservedAt: timestamp("reserved_at").notNull(),
    runId: uuid("run_id").unique(),
    acceptedAt: timestamp("accepted_at"),
  },
  (t) => {
    return [
      index("christmas_2026_by_user").on(t.userId, t.task),
      check("christmas_2026_task", sql`${t.task} BETWEEN 1 AND 6`),
      check(
        "christmas_2026_acceptance",
        sql`(${t.runId} IS NULL) = (${t.acceptedAt} IS NULL)`,
      ),
    ];
  },
);

// A claim records the request. Only signed invoice settlement fills in the receipt.
export const christmasClaims = pgTable(
  "christmas_2026_claims",
  {
    id: bigserial("id", { mode: "number" }).primaryKey(),
    requestId: uuid("request_id").notNull().unique(),
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),
    gift: integer("gift").notNull(),
    claimedAt: timestamp("claimed_at", { withTimezone: true }).notNull(),
    invoiceId: text("invoice_id").unique(),
    credits: integer("credits"),
    expiresAt: timestamp("expires_at", { withTimezone: true }),
  },
  (t) => {
    return [
      uniqueIndex("christmas_2026_user_gift").on(t.userId, t.gift),
      check("christmas_2026_gift", sql`${t.gift} BETWEEN 1 AND 6`),
      check(
        "christmas_2026_settlement",
        sql`num_nonnulls(${t.invoiceId},${t.credits},${t.expiresAt}) IN (0,3)`,
      ),
    ];
  },
);

export const christmasOrders = pgTable(
  "christmas_2026_orders",
  {
    id: bigserial("id", { mode: "number" }).primaryKey(),
    userId: text("user_id").notNull().unique(),
    orgId: text("org_id").notNull().unique(),
    customerId: text("customer_id").notNull().unique(),
    issuanceId: uuid("issuance_id").notNull().unique(),
    promotionCodeId: text("promotion_code_id").unique(),
    issuedAt: timestamp("issued_at", { withTimezone: true }),
    attempt: uuid("attempt").notNull(),
    category: text("category").notNull(),
    sessionId: text("session_id").unique(),
    reservedUntil: timestamp("reserved_until").notNull(),
    paidAt: timestamp("paid_at"),
  },
  (t) => {
    return [
      check(
        "christmas_2026_promotion",
        sql`(${t.issuedAt} IS NULL) = (${t.promotionCodeId} IS NULL)`,
      ),
      check("christmas_2026_category", sql`${t.category} IN ('topup','pro')`),
    ];
  },
);
