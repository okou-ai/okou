import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import {
  currentBinding,
  permissionAccount,
  storedToolRevision,
  rawAccessAllowed,
  type ToolView,
} from "./connector-tool-route";
import { auditEventSql, auditDetailsSql } from "./audit-event-sql";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import type { ApplyConnectorPermissions } from "@okouai/api-contracts/contracts/connector-permissions";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { and, count, eq, gt, inArray, notInArray, sql } from "drizzle-orm";

import {
  connectorAccessAccountOwner,
  type ConnectorAccessOwner,
} from "./connector-access-owner";
const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;

function resolveGrantExpiresAt(
  expiresIn: UserPermissionGrantExpiresIn | undefined,
  timestamp: Date,
): Date | null {
  switch (expiresIn) {
    case "1h": {
      return new Date(timestamp.getTime() + HOUR_MS);
    }
    case "24h": {
      return new Date(timestamp.getTime() + DAY_MS);
    }
    case "7d": {
      return new Date(timestamp.getTime() + 7 * DAY_MS);
    }
    case "always":
    case undefined: {
      return null;
    }
  }
}

export function connectorPermissionGrantOwner(owner: ConnectorAccessOwner) {
  return and(
    eq(connectorPermissionGrants.orgId, owner.orgId),
    eq(connectorPermissionGrants.userId, owner.userId),
    owner.target.kind === "builtin"
      ? eq(connectorPermissionGrants.connectorSlug, owner.target.connectorSlug)
      : eq(
          connectorPermissionGrants.customConnectorId,
          owner.target.customConnectorId,
        ),
  );
}

/** Patch or replace the member's explicit overlay in one owning statement. */
export function connectorPermissionMutationSql(
  owner: ConnectorAccessOwner,
  apply: ApplyConnectorPermissions,
  timestamp: Date,
  tools?: {
    view: ToolView;
    nextRevision?: string;
  },
) {
  const slug =
    owner.target.kind === "builtin" ? owner.target.connectorSlug : null;
  const customId =
    owner.target.kind === "custom" ? owner.target.customConnectorId : null;
  const conflict =
    owner.target.kind === "builtin"
      ? sql`(org_id, user_id, connector_slug, permission) WHERE connector_slug IS NOT NULL`
      : sql`(org_id, user_id, custom_connector_id, permission) WHERE custom_connector_id IS NOT NULL`;
  const values = apply.grants.map((grant) => {
    const expiresAt = resolveGrantExpiresAt(
      grant.action === "allow"
        ? (grant.expiresIn ?? (tools ? "1h" : undefined))
        : undefined,
      timestamp,
    );
    return sql`(${owner.orgId}::text, ${owner.userId}::text, ${slug}::varchar, ${customId}::uuid,
      ${grant.permission}::varchar, ${grant.action}::varchar,
      ${sql.param(expiresAt, connectorPermissionGrants.expiresAt)}::timestamp)`;
  });
  const requested = apply.grants.map((grant) => {
    return grant.permission;
  });
  const preserveExpiryPermissions = apply.grants.flatMap((grant) => {
    return apply.mode === "patch" &&
      grant.action === "allow" &&
      grant.expiresIn === undefined
      ? [grant.permission]
      : [];
  });
  const auditPermission = (
    action: "allow" | "deny" | "default" | undefined,
  ) => {
    const storedAction =
      action === undefined
        ? sql`${connectorPermissionGrants.action}`
        : sql`${sql.param(action)}::text`;
    return auditEventSql({
      ...owner,
      type: "connector",
      action: "permission.changed",
      connectorSlug: slug,
      customConnectorId: customId,
      details: auditDetailsSql({
        permissions: sql`jsonb_build_array(jsonb_build_object('permission', ${connectorPermissionGrants.permission},
      'action', ${storedAction}::text,
      'expiresAt', ${action === "default" ? sql`NULL::text` : sql`to_char(${connectorPermissionGrants.expiresAt}, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')`}))`,
      }),
    });
  };
  const savedExpiry = sql`CASE WHEN ${inArray(connectorPermissionGrants.permission, preserveExpiryPermissions)}
    AND ${connectorPermissionGrants.permissionType} = excluded.permission_type
    AND ${eq(connectorPermissionGrants.action, "allow")}
    AND ${gt(connectorPermissionGrants.expiresAt, timestamp)}
    THEN ${connectorPermissionGrants.expiresAt} ELSE excluded.expires_at END`;
  const ownerKey = {
    orgId: owner.orgId,
    userId: owner.userId,
    slug: slug ?? "",
  };
  const guard = tools
    ? sql`UPDATE ${connectors} SET tool_permission_revision=coalesce(${tools.nextRevision ?? null}::uuid,gen_random_uuid())
     WHERE ${connectors.id}=${permissionAccount(ownerKey, sql`${connectors.id}`)}
     AND ${storedToolRevision}=${tools.view.revision}::uuid AND ${currentBinding(ownerKey)}=${tools.view.binding}
     AND EXISTS (SELECT 1 FROM ${connectorCatalog} WHERE schema_version=5 AND hash=${tools.view.catalogHash})
     RETURNING tool_permission_revision AS id`
    : sql`SELECT ${connectors.id} FROM ${connectors} WHERE ${connectorAccessAccountOwner(owner)}
       AND ${slug ? rawAccessAllowed(slug) : sql`true`} LIMIT 1`;
  const permissionType = tools ? "tool" : "http";
  // Reset returns current presets to their defaults. All other tool names
  // stay in the member's list as denied, even after catalog changes.
  const preset =
    tools && apply.mode === "replace"
      ? sql`${connectorPermissionGrants.permission} = ANY(${sql.param(Object.keys(tools.view.policy.tools))}::text[])`
      : sql`false`;
  const saved =
    values.length === 0
      ? sql`SELECT ${count()} FROM removed_connector_grants`
      : sql`INSERT INTO ${connectorPermissionGrants}
      (org_id, user_id, connector_slug, custom_connector_id, permission, action, expires_at, permission_type)
      SELECT requested.*, ${permissionType}::connector_permission_type FROM (VALUES ${sql.join(values, sql`, `)})
        AS requested(org_id, user_id, connector_slug, custom_connector_id, permission, action, expires_at)
      WHERE EXISTS (SELECT 1 FROM owned_connector)
        AND (SELECT ${count()} FROM removed_connector_grants) >= 0
      ON CONFLICT ${conflict} DO UPDATE SET action = excluded.action,
        expires_at = ${savedExpiry},
        permission_type = excluded.permission_type
      WHERE (${connectorPermissionGrants.permissionType} = 'http' AND excluded.permission_type = 'tool')
        OR (${connectorPermissionGrants.permissionType} = excluded.permission_type
        AND (${connectorPermissionGrants.action} IS DISTINCT FROM excluded.action
        OR ${connectorPermissionGrants.expiresAt} IS DISTINCT FROM (${savedExpiry})))
      RETURNING id, ${auditPermission(undefined)} AS audit_event_id`;
  return sql`WITH owned_connector AS MATERIALIZED (
    ${guard}
  ), reset_personal_grants AS (
    UPDATE ${connectorPermissionGrants} SET action='deny',expires_at=NULL WHERE ${connectorPermissionGrantOwner(owner)}
      AND ${Boolean(tools) && apply.mode === "replace"} AND permission_type='tool' AND NOT (${preset}) AND action<>'deny'
      AND ${notInArray(connectorPermissionGrants.permission, requested)}
      AND EXISTS (SELECT 1 FROM owned_connector) RETURNING id,${auditPermission("deny")} AS audit_event_id
  ), removed_connector_grants AS (
    DELETE FROM ${connectorPermissionGrants} WHERE ${connectorPermissionGrantOwner(owner)}
      AND ${apply.mode === "replace"} AND ${eq(connectorPermissionGrants.permissionType, permissionType)}
      AND ${tools ? preset : sql`true`}
      AND ${notInArray(connectorPermissionGrants.permission, requested)}
      AND EXISTS (SELECT 1 FROM owned_connector) RETURNING id, ${auditPermission("default")} AS audit_event_id
  ), saved_connector_grants AS (${saved})
    SELECT id FROM owned_connector WHERE (SELECT ${count()} FROM saved_connector_grants) >= 0`;
}
