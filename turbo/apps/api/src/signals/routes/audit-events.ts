import { command } from "ccstate";
import { and, desc, eq, sql } from "drizzle-orm";
import {
  auditEventsContract,
  auditDetailsSchema,
} from "@okouai/api-contracts/contracts/audit-events";
import { auditEvents } from "@okouai/db/schema/audit-event";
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

const query$ = queryOf(auditEventsContract.list);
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
      accountId: auditEvents.accountId,
      deviceId: auditEvents.deviceId,
      connectionId: auditEvents.connectionId,
      connectionKind: auditEvents.connectionKind,
      threadId: auditEvents.threadId,
      runId: auditEvents.runId,
      sessionId: auditEvents.sessionId,
      requestId: auditEvents.requestId,
      source: auditEvents.source,
      details: auditEvents.details,
      occurredAt: auditEvents.occurredAt,
    })
    .from(auditEvents)
    .where(
      and(
        ownerWhere,
        query.type ? eq(auditEvents.type, query.type) : undefined,
        query.action ? eq(auditEvents.action, query.action) : undefined,
        query.outcome ? eq(auditEvents.outcome, query.outcome) : undefined,
        query.accountId
          ? eq(auditEvents.accountId, query.accountId)
          : undefined,
        query.deviceId ? eq(auditEvents.deviceId, query.deviceId) : undefined,
        query.connectionId
          ? eq(auditEvents.connectionId, query.connectionId)
          : undefined,
        query.connectorSlug
          ? eq(auditEvents.connectorSlug, query.connectorSlug)
          : undefined,
        query.threadId ? eq(auditEvents.threadId, query.threadId) : undefined,
        query.runId ? eq(auditEvents.runId, query.runId) : undefined,
        cursor,
      ),
    )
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
