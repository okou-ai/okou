import { connectors } from "@okouai/db/runtime/connector";
import { sshConnections } from "@okouai/db/runtime/ssh-connection";
import { vncConnections } from "@okouai/db/schema/vnc-connection";
import { sql, type SQLWrapper } from "drizzle-orm";
import type {
  AuditAction,
  AuditDetails,
  AuditType,
} from "@okouai/api-contracts/contracts/audit-events";
import { currentAuditContext } from "../../lib/audit-context";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";

type Value = string | boolean | number | null | undefined | SQLWrapper;
function valueSql(value: Value) {
  if (value === null || value === undefined || typeof value === "string") {
    return sql`${value ?? null}::text`;
  }
  if (typeof value === "boolean") {
    return sql`${value}::boolean`;
  }
  if (typeof value === "number") {
    return sql`${value}::numeric`;
  }
  return sql`${value}`;
}
export function auditDetailsSql(
  values: Partial<Record<keyof AuditDetails, Value>>,
) {
  return sql`jsonb_strip_nulls(jsonb_build_object(${sql.join(
    Object.entries(values).flatMap(([key, value]) => {
      const encoded = valueSql(value);
      const timestamp = key === "expiresAt" || key === "configurationCreatedAt";
      return [
        sql`${key}::text`,
        timestamp && value !== null && typeof value === "object"
          ? sql`to_char(${encoded}, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')`
          : encoded,
      ];
    }),
    sql`, `,
  )}))`;
}

/** Explicitly embedded in the owning mutation's RETURNING/CTE; rolls back with it. */
export function auditEventPayloadSql(args: {
  readonly orgId: string | SQLWrapper;
  readonly userId: string | SQLWrapper;
  readonly type: AuditType;
  readonly action: AuditAction | SQLWrapper;
  readonly outcome?: "success" | "failure" | "denied" | SQLWrapper;
  readonly connectorSlug?: string | null | SQLWrapper;
  readonly customConnectorId?: string | null | SQLWrapper;
  readonly accountId?: string | SQLWrapper;
  readonly deviceId?: string | null | SQLWrapper;
  readonly connectionId?: string | SQLWrapper;
  readonly connectionKind?: "ssh" | "vnc" | "desktop" | "ios";
  readonly threadId?: string | null | SQLWrapper;
  readonly runId?: string | null | SQLWrapper;
  readonly sessionId?: string | null | SQLWrapper;
  readonly sourceEventId?: string | SQLWrapper;
  readonly details?: SQLWrapper;
  readonly occurredAt?: SQLWrapper;
  readonly source?: string;
}) {
  const context = currentAuditContext();
  const auth = context?.auth;
  const runId = args.runId ?? auth?.runId ?? null;
  const payload = {
    org_id: args.orgId,
    user_id: args.userId,
    type: args.type,
    action: args.action,
    outcome: args.outcome ?? "success",
    actor_type: runId
      ? typeof runId === "string"
        ? "agent"
        : sql`CASE WHEN ${runId} IS NULL THEN 'system' ELSE 'agent' END`
      : auth
        ? "user"
        : "system",
    actor_user_id: auth?.userId ?? (runId ? args.userId : null),
    connector_slug: args.connectorSlug,
    custom_connector_id: args.customConnectorId,
    account_id: args.accountId,
    device_id: args.deviceId,
    connection_id: args.connectionId,
    connection_kind: args.connectionKind,
    thread_id: args.threadId,
    run_id: runId,
    session_id: args.sessionId,
    request_id: context?.requestId ?? null,
    source: args.source ?? context?.source ?? "system",
    source_event_id: args.sourceEventId,
    details: args.details ?? sql`'{}'::jsonb`,
    occurred_at: args.occurredAt ?? sql`clock_timestamp() AT TIME ZONE 'UTC'`,
  };
  return sql`jsonb_build_object(${sql.join(
    Object.entries(payload).flatMap(([key, value]) => {
      return [sql`${key}::text`, valueSql(value)];
    }),
    sql`, `,
  )})`;
}

export function auditEventSql(
  args: Parameters<typeof auditEventPayloadSql>[0],
) {
  const skipped = sql`NULL::uuid`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
  const append = sql`public.append_audit_event(${auditEventPayloadSql(args)})`;
  // Only insert branches of account upserts are new accounts. OAuth callbacks
  // also publish accounts without an authenticated session context.
  if (typeof args.action !== "string") {
    return sql`CASE WHEN ${valueSql(args.action)} = 'account.connected' THEN ${append} ELSE NULL::uuid END`.mapWith(
      nullableDriverValueDecoder(pgTextDecoder),
    );
  }
  if (
    args.action === "account.connected" ||
    args.action === "account.disconnected"
  ) {
    return append.mapWith(nullableDriverValueDecoder(pgTextDecoder));
  }
  const auth = currentAuditContext()?.auth;
  if (!auth || auth.runId || args.runId) {
    return skipped;
  }
  const details = args.details ?? sql`'{}'::jsonb`;
  switch (args.action) {
    case "permission.changed": {
      return sql`CASE WHEN EXISTS (
        SELECT 1 FROM jsonb_array_elements(${details}->'permissions') AS grant_detail
        WHERE grant_detail->>'action' = 'allow'
      ) THEN ${append} ELSE NULL::uuid END`.mapWith(
        nullableDriverValueDecoder(pgTextDecoder),
      );
    }
    case "account.access_changed":
    case "device.access_changed":
    case "connection.access_changed": {
      return sql`CASE WHEN ${details}->'allowed' = 'true'::jsonb THEN ${append} ELSE NULL::uuid END`.mapWith(
        nullableDriverValueDecoder(pgTextDecoder),
      );
    }
    default: {
      return skipped;
    }
  }
}

export function sshConnectionAuditSql(action: AuditAction) {
  return remoteConnectionAuditSql(sshConnections, "ssh", action).as(
    "audit_event_id",
  );
}

export function vncConnectionAuditSql(action: AuditAction) {
  return remoteConnectionAuditSql(vncConnections, "vnc", action).as(
    "audit_event_id",
  );
}

export function connectorAccountAuditSql(
  action: AuditAction | SQLWrapper,
  options?: {
    readonly threadId?: string;
    readonly details?: SQLWrapper;
    readonly sourceEventId?: string;
  },
) {
  return auditEventSql({
    orgId: connectors.orgId,
    userId: connectors.userId,
    type: "connector",
    action,
    connectorSlug: connectors.connectorSlug,
    customConnectorId: connectors.customConnectorId,
    accountId: connectors.id,
    threadId: options?.threadId,
    sourceEventId: options?.sourceEventId,
    details:
      options?.details ??
      auditDetailsSql({
        displayName: connectors.displayName,
        authMethod: connectors.authMethod,
        isDefault: connectors.isDefault,
        allowed: connectors.chatAccessAllowed,
        expiresAt: connectors.chatAccessExpiresAt,
      }),
  });
}

export function remoteConnectionAuditSql(
  table: {
    readonly id: SQLWrapper;
    readonly orgId: SQLWrapper;
    readonly userId: SQLWrapper;
    readonly remoteDeviceId: SQLWrapper;
    readonly displayName: SQLWrapper;
    readonly createdAt?: SQLWrapper;
    readonly credentialId?: SQLWrapper;
  },
  kind: "ssh" | "vnc" | "desktop" | "ios",
  action: AuditAction | SQLWrapper,
) {
  return auditEventSql({
    orgId: table.orgId,
    userId: table.userId,
    type: "remote_device",
    action,
    deviceId: table.remoteDeviceId,
    connectionId: table.id,
    connectionKind: kind,
    details: auditDetailsSql({
      displayName: table.displayName,
      configurationCreatedAt: table.createdAt,
      credentialId: table.credentialId,
    }),
  });
}

export function threadRemoteAccessAuditSql(
  owner: {
    readonly orgId: string;
    readonly userId: string;
    readonly chatThreadId: string;
    readonly connectionId: string;
  },
  kind: "ssh" | "vnc",
  enabled: boolean | null,
) {
  const connection = kind === "ssh" ? sshConnections : vncConnections;
  return auditEventSql({
    orgId: owner.orgId,
    userId: owner.userId,
    type: "remote_device",
    action: "connection.access_changed",
    connectionId: owner.connectionId,
    connectionKind: kind,
    threadId: owner.chatThreadId,
    deviceId: sql`(SELECT ${connection.remoteDeviceId} FROM ${connection} WHERE ${connection.id} = ${owner.connectionId}::uuid)`,
    details: auditDetailsSql({
      allowed: enabled,
      operation:
        enabled === null ? "thread_override.clear" : "thread_override.set",
      displayName: sql`(SELECT ${connection.displayName} FROM ${connection} WHERE ${connection.id} = ${owner.connectionId}::uuid)`,
    }),
  });
}
