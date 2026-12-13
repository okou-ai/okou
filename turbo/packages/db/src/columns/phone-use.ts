import { boolean, integer, text, timestamp, uuid } from "drizzle-orm/pg-core";
export function phoneUseColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    installationId: uuid("installation_id").notNull(),
    sessionId: text("session_id").notNull(),
    generation: integer("generation").notNull().default(1),
    displayName: text("display_name").notNull(),
    nameCustomized: boolean("name_customized").default(false).notNull(),
    accessAllowed: boolean("access_allowed").default(false).notNull(),
    accessExpiresAt: timestamp("access_expires_at"),
    osVersion: text("os_version").notNull(),
    appVersion: text("app_version").notNull(),
    ready: boolean("ready").notNull().default(false),
    lastSeenAt: timestamp("last_seen_at").notNull().defaultNow(),
    createdAt: timestamp("created_at").notNull().defaultNow(),
  };
}
