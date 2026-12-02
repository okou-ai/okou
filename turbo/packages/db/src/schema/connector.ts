import {
  boolean,
  check,
  foreignKey,
  index,
  pgTable,
  unique,
  uniqueIndex,
} from "drizzle-orm/pg-core";
import { sql } from "drizzle-orm";

import { connectorColumns } from "../columns/connector";
import { orgCustomConnectors } from "./org-custom-connector";

/**
 * Connectors table
 * Stores metadata for connected third-party services (GitHub, etc.)
 * Actual secrets stored in secrets table with type="connector"
 * A connection belongs to either one built-in connector slug or one
 * organization-defined custom connector.
 */
export const connectors = pgTable(
  "connectors",
  {
    ...connectorColumns(),
    // Older APIs still include this column in generated SQL.
    // #50170 tracks removal after request drain and rollback enforcement.
    defaultEnabledForChats: boolean("default_enabled_for_chats")
      .default(true)
      .notNull(),
  },
  (table) => {
    return [
      index("idx_connectors_org").on(table.orgId),
      uniqueIndex("idx_connectors_builtin_external_identity")
        .on(
          table.orgId,
          table.userId,
          table.connectorSlug,
          table.externalId,
          table.externalIssuer,
          sql`(CASE WHEN ${table.connectorSlug} = 'aws' THEN substring(${table.externalUsername} from '[(]([^()]+)[)]$') WHEN ${table.connectorSlug} IN ('notion', 'slack', 'hubspot') AND ${table.externalIssuer} = '' THEN NULL ELSE '' END)`,
        )
        .where(
          sql`${table.connectorSlug} IS NOT NULL AND ${table.externalId} IS NOT NULL AND ${table.externalId} <> ''`,
        ),
      uniqueIndex("idx_connectors_custom_external_identity")
        .on(
          table.orgId,
          table.userId,
          table.customConnectorId,
          table.externalId,
          table.externalIssuer,
        )
        .where(
          sql`${table.customConnectorId} IS NOT NULL AND ${table.externalId} IS NOT NULL AND ${table.externalId} <> ''`,
        ),
      index("idx_connectors_stripe_oauth_external_id")
        .on(table.externalId)
        .where(
          sql`${table.connectorSlug} = 'stripe' AND ${table.authMethod} = 'oauth'`,
        ),
      index("idx_connectors_org_user_custom_connector")
        .on(
          table.orgId,
          table.userId,
          table.customConnectorId,
          table.createdAt,
          table.id,
        )
        .where(sql`${table.customConnectorId} IS NOT NULL`),
      uniqueIndex("idx_connectors_org_user_custom_connector_default")
        .on(table.orgId, table.userId, table.customConnectorId)
        .where(
          sql`${table.customConnectorId} IS NOT NULL AND ${table.isDefault} = true`,
        ),
      unique("idx_connectors_id_org_user").on(
        table.id,
        table.orgId,
        table.userId,
      ),
      unique("idx_connectors_id_slug").on(table.id, table.connectorSlug),
      unique("idx_connectors_id_custom_connector").on(
        table.id,
        table.customConnectorId,
      ),
      foreignKey({
        name: "fk_connectors_custom_connector",
        columns: [table.customConnectorId, table.orgId],
        foreignColumns: [orgCustomConnectors.id, orgCustomConnectors.orgId],
      }).onDelete("cascade"),
      check(
        "chk_connectors_identity",
        sql`num_nonnulls(${table.connectorSlug}, ${table.customConnectorId}) = 1`,
      ),
      check(
        "chk_connectors_chat_access_expiry",
        sql`${table.chatAccessExpiresAt} IS NULL OR ${table.chatAccessAllowed} IS TRUE`,
      ),
      index("idx_connectors_org_user_slug")
        .on(
          table.orgId,
          table.userId,
          table.connectorSlug,
          table.createdAt,
          table.id,
        )
        .where(sql`${table.connectorSlug} IS NOT NULL`),
      uniqueIndex("idx_connectors_org_user_slug_default")
        .on(table.orgId, table.userId, table.connectorSlug)
        .where(
          sql`${table.connectorSlug} IS NOT NULL AND ${table.isDefault} = true`,
        ),
      check(
        "chk_connectors_storage_version_positive",
        sql`${table.storageVersion} > 0`,
      ),
      check(
        "chk_connectors_automatic_auth_type",
        sql`${table.automaticAuthType} IS NULL OR (
          ${table.connectorSlug} IS NOT NULL
          AND ${table.automaticAuthType} IN ('none', 'oauth')
          AND (${table.automaticAuthType} <> 'none' OR ${table.tokenExpiresAt} IS NULL)
        )`,
      ),
    ];
  },
);
