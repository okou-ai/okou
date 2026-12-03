import { integer, pgTable, text, timestamp } from "drizzle-orm/pg-core";

/**
 * Built-in image usage of members of free-plan workspaces.
 *
 * One row per user counts the images completed in the current 30-day cycle.
 * Cycles are anchored to the account's registration time, and `resets_at` ends
 * the current one. A row exists only while the user generates images as a
 * free-plan member; image generation from a paid workspace deletes it.
 */
export const freeImageQuotas = pgTable("free_image_quotas", {
  userId: text("user_id").primaryKey(),
  usedCount: integer("used_count").notNull().default(0),
  resetsAt: timestamp("resets_at").notNull(),
});
