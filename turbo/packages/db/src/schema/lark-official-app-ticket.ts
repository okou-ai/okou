import { bigint, pgTable, text, timestamp } from "drizzle-orm/pg-core";

// Retain the physical schema while outgoing API versions and rollback targets
// can still persist tickets. The retired integration has no runtime consumers.
export const larkOfficialAppTickets = pgTable("lark_official_app_tickets", {
  appId: text("app_id").primaryKey(),
  encryptedTicket: text("encrypted_ticket").notNull(),
  eventTimestamp: bigint("event_timestamp", { mode: "number" }).notNull(),
  updatedAt: timestamp("updated_at").defaultNow().notNull(),
});
