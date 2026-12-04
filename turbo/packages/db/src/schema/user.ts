import {
  pgTable,
  text,
  boolean,
  integer,
  timestamp,
} from "drizzle-orm/pg-core";

export const users = pgTable("users", {
  id: text("id").primaryKey(),
  emailUnsubscribed: boolean("email_unsubscribed").notNull().default(false),
  // Legacy invitation-attempt counter retained for overlapping API builds.
  freeMemberInvitationAttempts: integer("free_member_invitation_attempts")
    .notNull()
    .default(0),
  createdAt: timestamp("created_at").defaultNow().notNull(),
  updatedAt: timestamp("updated_at").defaultNow().notNull(),
});
