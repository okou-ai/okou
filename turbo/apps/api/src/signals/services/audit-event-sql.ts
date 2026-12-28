import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { connectors } from "@okouai/db/runtime/connector";
import { sql, type SQLWrapper } from "drizzle-orm";
import type {
  AuditAction,
  AuditDetails,
  AuditEvent,
  AuditType,
} from "@okouai/api-contracts/contracts/audit-events";
import type { NODE_AUDIT_ACTIONS } from "@okouai/api-contracts/validators/audit-events";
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

function auditActor(
  runId: string | SQLWrapper | null,
  tokenType: string | undefined,
) {
  if (runId) {
    return typeof runId === "string"
      ? "agent"
      : sql`CASE WHEN ${valueSql(runId)} IS NULL THEN 'system' ELSE 'agent' END`;
  }
  if (tokenType === "remote-agent") {
    return "agent";
  }
  return tokenType ? "user" : "system";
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
  readonly connectionKind?: AuditEvent["connectionKind"] | SQLWrapper;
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
    actor_type: auditActor(runId, auth?.tokenType),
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
    args.action === "connection.node_added" ||
    args.action === "connection.node_removed" ||
    args.action === "connection.node_shared" ||
    args.action === "account.connected" ||
    args.action === "account.default_changed" ||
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
    case "device.access_limit_changed":
    case "verification.checked":
    case "connection.accessed": {
      return append.mapWith(nullableDriverValueDecoder(pgTextDecoder));
    }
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

export function connectorAccountAuditSql(
  action: AuditAction | SQLWrapper,
  options?: {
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
  action: (typeof NODE_AUDIT_ACTIONS)[number],
  when?: SQLWrapper,
) {
  const event = auditEventSql({
    orgId: computerUseHosts.orgId,
    userId: computerUseHosts.userId,
    type: "remote_device",
    action,
    deviceId: computerUseHosts.id,
    connectionId: computerUseHosts.id,
    connectionKind: computerUseHosts.hostKind,
    details: auditDetailsSql({
      displayName: computerUseHosts.displayName,
      configurationCreatedAt: computerUseHosts.createdAt,
    }),
  });
  return when
    ? sql`CASE WHEN ${when} THEN ${event} END`.mapWith(
        nullableDriverValueDecoder(pgTextDecoder),
      )
    : event;
}
