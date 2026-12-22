import { boolean, pgTable, text, timestamp } from "drizzle-orm/pg-core";

/**
 * Clerk lookups that `user_cache` cannot hold because it requires an email:
 * owners that do not exist, and owners without an email address.
 */
export const workflowOwnerProfileCache = pgTable(
  "workflow_owner_profile_cache",
  {
    userId: text("user_id").primaryKey(),
    found: boolean("found").notNull(),
    displayName: text("display_name"),
    imageUrl: text("image_url"),
    expiresAt: timestamp("expires_at").notNull(),
  },
);
