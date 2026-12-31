import { connectorPermissionMutation } from "./connector-mutation";
import type { ActionWrite } from "./chat-action-continuation";
import { currentCatalogSchema } from "./connector-catalog-columns";
import { connectorCatalog } from "@okouai/db/runtime/connector-catalog";
import { currentBinding, matchingToolPolicy } from "./connector-tool-route";
import { auditEventSql, auditDetailsSql } from "./audit-event-sql";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import type { ApplyConnectorPermissions } from "@okouai/api-contracts/contracts/connector-permissions";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import {
  and,
  count,
  eq,
  exists,
  gt,
  inArray,
  notInArray,
  sql,
  type SQL,
} from "drizzle-orm";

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

interface ToolApproval {
  catalogHash: string;
  connectionId: string;
  binding: string;
  write?: ActionWrite;
  answerable: ReturnType<typeof and>;
  encryptedInvocation: string;
}

function permissionWriteGuard(
  owner: ConnectorAccessOwner,
  personal: readonly string[],
  approval?: ToolApproval,
) {
  const account = sql`SELECT ${connectors.id} FROM ${connectors}
    WHERE ${connectorAccessAccountOwner(owner)}`;
  // Reject the whole batch if any personal name was already removed.
  if (personal.length) {
    return sql`${account} AND (SELECT ${count()} FROM ${connectorPermissionGrants}
      WHERE ${connectorPermissionGrantOwner(owner)}
        AND ${inArray(connectorPermissionGrants.permission, personal)}) = ${personal.length} LIMIT 1`;
  }
  if (!approval || owner.target.kind === "custom") {
    return sql`${account} LIMIT 1`;
  }
  const slug = owner.target.connectorSlug;
  const unchanged = matchingToolPolicy(
    slug,
    approval.catalogHash,
    connectorCatalog.hash,
  );
  const active = sql`${account} AND EXISTS (
    SELECT 1 FROM ${connectorCatalog} WHERE ${currentCatalogSchema}
      AND (${connectorCatalog.hash}=${approval.catalogHash} OR ${exists(unchanged)}))`;
  // Only the first answer can grant access. Commit both changes in one statement
  // so a lost response or a later resume can never reapply a revoked permission.
  const guard = sql`${approval.answerable} AND EXISTS (${active}
      AND ${connectors.id}=${approval.connectionId}
      AND NOT ${connectors.needsReconnect} AND ${memberConnectorAccountAllowedSql()}
      AND ${currentBinding({ ...owner, slug })}=${approval.binding})`;
  const write = approval.write;
  const update = sql`UPDATE ${mcpElicitations} SET encrypted_invocation=${approval.encryptedInvocation} WHERE ${guard}`;
  if (!write) {
    return sql`${update} RETURNING id`;
  }
  return sql`${write.claim(sql`EXISTS (SELECT 1 FROM ${mcpElicitations} WHERE ${guard})`)})${write.continuation},
   owned_connector AS MATERIALIZED (${update} AND EXISTS (SELECT 1 FROM claimed) RETURNING id`;
}

/** Patch or replace the member's explicit overlay in one owning statement. */
export function connectorPermissionMutationSql(
  owner: ConnectorAccessOwner,
  apply: ApplyConnectorPermissions & { personal?: ReadonlySet<string> },
  timestamp: Date,
  approval?: ToolApproval,
) {
  const slug =
    owner.target.kind === "builtin" ? owner.target.connectorSlug : null;
  const customId =
    owner.target.kind === "custom" ? owner.target.customConnectorId : null;
  const conflict =
    owner.target.kind === "builtin"
      ? sql`(org_id, user_id, connector_slug, permission) WHERE connector_slug IS NOT NULL`
      : sql`(org_id, user_id, custom_connector_id, permission) WHERE custom_connector_id IS NOT NULL`;
  const values: SQL[] = [];
  const edits: SQL[] = [];
  for (const grant of apply.grants) {
    const expiresAt = resolveGrantExpiresAt(
      grant.action === "allow" ? grant.expiresIn : undefined,
      timestamp,
    );
    const value = sql`(${grant.permission}::varchar, ${grant.action}::varchar,
      ${sql.param(expiresAt, connectorPermissionGrants.expiresAt)}::timestamp)`;
    if (apply.personal?.has(grant.permission)) {
      edits.push(value);
    } else {
      values.push(value);
    }
  }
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
    AND ${eq(connectorPermissionGrants.action, "allow")}
    AND ${gt(connectorPermissionGrants.expiresAt, timestamp)}
    THEN ${connectorPermissionGrants.expiresAt} ELSE excluded.expires_at END`;
  const changed = sql`${connectorPermissionGrants.action} IS DISTINCT FROM excluded.action
    OR ${connectorPermissionGrants.expiresAt} IS DISTINCT FROM (${savedExpiry})`;
  // Only an approval can create a personal name. UPDATE cannot reinsert a
  // grant deleted by a concurrent reset after the statement snapshot.
  const edited = edits.length
    ? sql`, edited_connector_grants AS (
    UPDATE ${connectorPermissionGrants}
    SET action = excluded.action, expires_at = ${savedExpiry}
    FROM (VALUES ${sql.join(edits, sql`, `)}) AS excluded(permission, action, expires_at)
    WHERE ${connectorPermissionGrantOwner(owner)}
      AND ${connectorPermissionGrants.permission} = excluded.permission
      AND EXISTS (SELECT 1 FROM owned_connector) AND (${changed})
    RETURNING ${connectorPermissionMutation()} AS stream_seq, ${auditPermission(undefined)} AS audit_event_id
  )`
    : sql``;
  const saved =
    values.length === 0
      ? sql`SELECT ${count()} FROM removed_connector_grants`
      : sql`INSERT INTO ${connectorPermissionGrants}
      (org_id, user_id, connector_slug, custom_connector_id, permission, action, expires_at)
      SELECT ${owner.orgId}::text, ${owner.userId}::text, ${slug}::varchar, ${customId}::uuid, requested.*
      FROM (VALUES ${sql.join(values, sql`, `)}) AS requested(permission, action, expires_at)
      WHERE EXISTS (SELECT 1 FROM owned_connector)
        AND (SELECT ${count()} FROM removed_connector_grants) >= 0
      ON CONFLICT ${conflict} DO UPDATE SET action = excluded.action,
        expires_at = ${savedExpiry}
      WHERE ${changed}
      RETURNING id, ${connectorPermissionMutation()} AS stream_seq, ${auditPermission(undefined)} AS audit_event_id`;
  return sql`WITH ${approval?.write ? sql`claimed` : sql`owned_connector`} AS MATERIALIZED (
    ${permissionWriteGuard(owner, [...(apply.personal ?? [])], approval)}
  ), removed_connector_grants AS (
    DELETE FROM ${connectorPermissionGrants} WHERE ${connectorPermissionGrantOwner(owner)}
      AND ${apply.mode === "replace"}
      AND ${notInArray(connectorPermissionGrants.permission, requested)}
      AND EXISTS (SELECT 1 FROM owned_connector) RETURNING id, ${connectorPermissionMutation(true)} AS stream_seq, ${auditPermission("default")} AS audit_event_id
  )${edited}, saved_connector_grants AS (${saved})
    SELECT id FROM owned_connector WHERE (SELECT ${count()} FROM saved_connector_grants) >= 0`;
}
