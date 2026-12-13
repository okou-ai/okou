import {
  CONNECTOR_AUDIT_HISTORY_ACTIONS,
  REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS,
} from "@okouai/api-contracts/validators/audit-events";
import { command } from "ccstate";
import {
  and,
  desc,
  eq,
  gte,
  ilike,
  inArray,
  isNull,
  lt,
  or,
  sql,
} from "drizzle-orm";
import {
  auditEventsContract,
  auditDetailsSchema,
} from "@okouai/api-contracts/contracts/audit-events";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { auditEvents } from "@okouai/db/schema/audit-event";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { phoneUseDevices } from "@okouai/db/runtime/phone-use";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import { db$ } from "../external/db";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import type { RouteEntry } from "../route-entry";

function escapeLikePattern(raw: string): string {
  return `%${raw
    .replaceAll("\\", String.raw`\\`)
    .replaceAll("%", String.raw`\%`)
    .replaceAll("_", String.raw`\_`)}%`;
}

function searchFilter(rawQuery: string | undefined) {
  if (!rawQuery) {
    return undefined;
  }
  const pattern = escapeLikePattern(rawQuery);
  return or(
    ilike(auditEvents.connectorSlug, pattern),
    ilike(auditEvents.action, pattern),
    ilike(auditEvents.source, pattern),
    ilike(auditEvents.connectionKind, pattern),
    ilike(auditEvents.sessionId, pattern),
    ilike(sql`${auditEvents.details}->>'displayName'`, pattern),
    ilike(sql`${auditEvents.details}->>'operation'`, pattern),
    ilike(sql`${auditEvents.details}->>'permission'`, pattern),
    sql`EXISTS (
      SELECT 1 FROM jsonb_array_elements(${auditEvents.details}->'permissions') AS grant_detail
      WHERE ${ilike(sql`grant_detail->>'permission'`, pattern)}
    )`,
    ilike(sql`${auditEvents.details}->>'host'`, pattern),
    ilike(sql`${auditEvents.details}->>'reason'`, pattern),
    ilike(chatThreads.title, pattern),
    ilike(computerUseHosts.displayName, pattern),
    ilike(phoneUseDevices.displayName, pattern),
    ilike(orgCustomConnectors.displayName, pattern),
    ilike(orgCustomConnectors.slug, pattern),
    ilike(sql`${auditEvents.id}::text`, pattern),
    ilike(sql`${auditEvents.accountId}::text`, pattern),
    ilike(sql`${auditEvents.deviceId}::text`, pattern),
    ilike(sql`${auditEvents.connectionId}::text`, pattern),
    ilike(sql`${auditEvents.customConnectorId}::text`, pattern),
    ilike(sql`${auditEvents.threadId}::text`, pattern),
    ilike(sql`${auditEvents.runId}::text`, pattern),
    ilike(sql`${auditEvents.requestId}::text`, pattern),
  );
}

/** Apply the write policy to historical rows before limiting or paginating. */
function memberHistoryFilter() {
  return and(
    eq(auditEvents.outcome, "success"),
    or(
      and(
        eq(auditEvents.type, "connector"),
        inArray(auditEvents.action, CONNECTOR_AUDIT_HISTORY_ACTIONS),
      ),
      and(
        eq(auditEvents.type, "remote_device"),
        inArray(auditEvents.action, REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS),
      ),
    ),
    or(
      inArray(auditEvents.action, [
        "account.connected",
        "account.disconnected",
      ]),
      and(
        eq(auditEvents.actorType, "user"),
        isNull(auditEvents.runId),
        or(
          and(
            eq(auditEvents.action, "permission.changed"),
            sql`EXISTS (
              SELECT 1 FROM jsonb_array_elements(${auditEvents.details}->'permissions') AS grant_detail
              WHERE grant_detail->>'action' = 'allow'
            )`,
          ),
          and(
            inArray(auditEvents.action, [
              "account.access_changed",
              "device.access_changed",
              "connection.access_changed",
            ]),
            sql`${auditEvents.details}->'allowed' = 'true'::jsonb`,
          ),
        ),
      ),
    ),
  );
}

const query$ = queryOf(auditEventsContract.list);

type AuditListQuery = ReturnType<typeof query$.read>;

function buildAuditWhere(
  ownerWhere: ReturnType<typeof and>,
  query: AuditListQuery,
  cursor: ReturnType<typeof sql>,
) {
  return and(
    ownerWhere,
    memberHistoryFilter(),
    query.type ? eq(auditEvents.type, query.type) : undefined,
    query.action ? eq(auditEvents.action, query.action) : undefined,
    query.outcome ? eq(auditEvents.outcome, query.outcome) : undefined,
    query.actorType ? eq(auditEvents.actorType, query.actorType) : undefined,
    query.accountId ? eq(auditEvents.accountId, query.accountId) : undefined,
    query.deviceId ? eq(auditEvents.deviceId, query.deviceId) : undefined,
    query.connectionId
      ? eq(auditEvents.connectionId, query.connectionId)
      : undefined,
    query.connectorSlug
      ? eq(auditEvents.connectorSlug, query.connectorSlug)
      : undefined,
    query.customConnectorId
      ? eq(auditEvents.customConnectorId, query.customConnectorId)
      : undefined,
    query.threadId ? eq(auditEvents.threadId, query.threadId) : undefined,
    query.runId ? eq(auditEvents.runId, query.runId) : undefined,
    query.since
      ? gte(auditEvents.occurredAt, new Date(query.since))
      : undefined,
    query.until ? lt(auditEvents.occurredAt, new Date(query.until)) : undefined,
    searchFilter(query.q),
    cursor,
  );
}

const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  set(setResHeader$, "Cache-Control", "no-store");
  const featureContext = await set(
    loadUserFeatureSwitchContext$,
    owner.orgId,
    owner.userId,
    signal,
  );
  if (!isFeatureEnabled(FeatureSwitchKey.AuditEvents, featureContext)) {
    return resourceUnavailable("Audit history is not available");
  }
  const query = get(query$);
  const db = get(db$);
  const ownerWhere = and(
    eq(auditEvents.orgId, owner.orgId),
    eq(auditEvents.userId, owner.userId),
  );
  const cursor = query.before
    ? sql`${auditEvents.sequence} < (${db
        .select({ sequence: auditEvents.sequence })
        .from(auditEvents)
        .where(and(ownerWhere, eq(auditEvents.id, query.before)))
        .limit(1)})`
    : sql`true`;
  const rows = await db
    .select({
      id: auditEvents.id,
      type: auditEvents.type,
      action: auditEvents.action,
      outcome: auditEvents.outcome,
      actorType: auditEvents.actorType,
      actorUserId: auditEvents.actorUserId,
      connectorSlug: auditEvents.connectorSlug,
      customConnectorId: auditEvents.customConnectorId,
      customConnectorName: orgCustomConnectors.displayName,
      accountId: auditEvents.accountId,
      deviceId: auditEvents.deviceId,
      deviceName:
        sql`coalesce(${computerUseHosts.displayName}, ${phoneUseDevices.displayName})`.mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
      connectionId: auditEvents.connectionId,
      connectionKind: auditEvents.connectionKind,
      threadId: auditEvents.threadId,
      threadTitle: chatThreads.title,
      runId: auditEvents.runId,
      sessionId: auditEvents.sessionId,
      requestId: auditEvents.requestId,
      source: auditEvents.source,
      details: auditEvents.details,
      occurredAt: auditEvents.occurredAt,
    })
    .from(auditEvents)
    .leftJoin(
      chatThreads,
      and(
        eq(chatThreads.id, auditEvents.threadId),
        eq(chatThreads.orgId, owner.orgId),
        eq(chatThreads.userId, owner.userId),
      ),
    )
    .leftJoin(
      computerUseHosts,
      and(
        eq(auditEvents.connectionKind, "desktop"),
        eq(computerUseHosts.id, auditEvents.connectionId),
        eq(computerUseHosts.orgId, owner.orgId),
        eq(computerUseHosts.userId, owner.userId),
      ),
    )
    .leftJoin(
      phoneUseDevices,
      and(
        eq(auditEvents.connectionKind, "ios"),
        eq(phoneUseDevices.id, auditEvents.connectionId),
        eq(phoneUseDevices.orgId, owner.orgId),
        eq(phoneUseDevices.userId, owner.userId),
      ),
    )
    .leftJoin(
      orgCustomConnectors,
      and(
        eq(orgCustomConnectors.id, auditEvents.customConnectorId),
        eq(orgCustomConnectors.orgId, owner.orgId),
      ),
    )
    .where(buildAuditWhere(ownerWhere, query, cursor))
    .orderBy(desc(auditEvents.sequence))
    .limit(query.limit + 1);
  signal.throwIfAborted();
  const page = rows.slice(0, query.limit);
  return {
    status: 200 as const,
    body: {
      events: page.map((row) => {
        return {
          ...row,
          details: auditDetailsSchema.parse(row.details),
          occurredAt: row.occurredAt.toISOString(),
        };
      }),
      nextCursor: rows.length > query.limit ? (page.at(-1)?.id ?? null) : null,
    },
  };
});

export const auditEventsRoutes: readonly RouteEntry[] = [
  {
    route: auditEventsContract.list,
    handler: authRoute(
      { requireOrganization: true, accept: ["session", "pat"] },
      list$,
    ),
  },
];
