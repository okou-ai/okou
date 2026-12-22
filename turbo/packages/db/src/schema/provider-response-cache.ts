import { jsonb, pgTable, text, timestamp } from "drizzle-orm/pg-core";

/**
 * Read-through copies of provider responses that API requests may share, such
 * as provider access tokens, release manifests and rate-limit deadlines. A row
 * is only a copy: losing it costs one more provider request. Tokens are stored
 * encrypted.
 */
export const providerResponseCache = pgTable("provider_response_cache", {
  key: text("key").primaryKey(),
  value: jsonb("value").$type<unknown>().notNull(),
  expiresAt: timestamp("expires_at").notNull(),
});
