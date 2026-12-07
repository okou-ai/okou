import { boolean, text, timestamp } from "drizzle-orm/pg-core";

export function userColumns() {
  return {
    id: text("id").primaryKey(),
    emailUnsubscribed: boolean("email_unsubscribed").notNull().default(false),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}
