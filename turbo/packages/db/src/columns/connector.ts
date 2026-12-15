import {
  bigint,
  boolean,
  text,
  timestamp,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";

/** Active account columns shared by the physical and runtime mappings. */
export function connectorColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    connectorSlug: varchar("connector_slug", { length: 64 }),
    customConnectorId: uuid("custom_connector_id"),
    displayName: varchar("display_name", { length: 255 }),
    isDefault: boolean("is_default").default(true).notNull(),
    chatAccessAllowed: boolean("chat_access_allowed").default(true).notNull(),
    chatAccessExpiresAt: timestamp("chat_access_expires_at"),
    // Member-wide tool edits rotate this on the oldest connected account, even for an empty reset.
    toolPermissionRevision: uuid("tool_permission_revision"),
    authMethod: varchar("auth_method", { length: 50 }).notNull(), // "oauth"
    // Builtin Automatic keeps the catalog method ID and records its resolution separately.
    automaticAuthType: varchar("automatic_auth_type", { length: 8 }).$type<
      "none" | "oauth"
    >(),
    storageVersion: bigint("storage_version", { mode: "number" }).notNull(),

    // External account info (from OAuth)
    externalId: varchar("external_id", { length: 255 }),
    externalIssuer: text("external_issuer").notNull().default(""),
    externalUsername: varchar("external_username", { length: 255 }),
    externalEmail: varchar("external_email", { length: 255 }),
    oauthScopes: text("oauth_scopes"), // Custom grants; legacy built-in fact and requested mirror for new built-in writes
    oauthGrantedScopes: text("oauth_granted_scopes"), // JSON array of effective built-in OAuth grants
    tokenExpiresAt: timestamp("token_expires_at"), // null = unknown; refreshable OAuth connectors auto-refresh on next use to backfill
    userId: text("user_id").notNull(),
    orgId: text("org_id").notNull(),

    needsReconnect: boolean("needs_reconnect").notNull().default(false),
    reconnectReason: varchar("reconnect_reason", { length: 64 }),

    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}
