import {
  NODE_AUDIT_ACTIONS,
  CONNECTOR_AUDIT_HISTORY_ACTIONS,
  REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS,
} from "@okouai/api-contracts/validators/audit-events";
import { alias } from "drizzle-orm/pg-core";
import { array, object, uuid } from "zod";
import { command } from "ccstate";
import {
  and,
  type SQLWrapper,
  desc,
  eq,
  gte,
  gt,
  notExists,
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
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { resourceUnavailable } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import { db$, type ReadonlyDb } from "../external/db";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { loadOrgPlanCapabilities$ } from "../services/org-plan-entitlement-read.service";
import type { RouteEntry } from "../route-entry";

const grantDetailsSchema = auditDetailsSchema.required({ permissions: true });

function hasAllowedGrant(event: { readonly details: SQLWrapper }) {
  return sql`EXISTS (
    SELECT 1 FROM jsonb_array_elements(${event.details}->'permissions') AS grant_detail
    WHERE grant_detail->>'action' = 'allow'
  )`;
}

// Keep the newest event as the cursor. Look beyond the cursor for newer
// siblings so older grants cannot reappear on the next page.
function permissionBatch(db: ReadonlyDb) {
  const member = alias(auditEvents, "batch_member");
  const eligible = and(
    eq(auditEvents.action, "permission.changed"),
    sql`${auditEvents.requestId} IS NOT NULL`,
  );
  const sameBatch = and(
    eq(member.requestId, auditEvents.requestId),
    eq(member.orgId, auditEvents.orgId),
    eq(member.userId, auditEvents.userId),
    eq(member.type, "connector"),
    eq(member.action, "permission.changed"),
    eq(member.outcome, "success"),
    eq(member.actorType, "user"),
    isNull(member.runId),
    sql`${member.connectorSlug} IS NOT DISTINCT FROM ${auditEvents.connectorSlug}`,
    sql`${member.customConnectorId} IS NOT DISTINCT FROM ${auditEvents.customConnectorId}`,
    hasAllowedGrant(member),
  );
  const newer = db
    .select({ id: member.id })
    .from(member)
    .where(and(sameBatch, gt(member.sequence, auditEvents.sequence)));
  const decoder = nullableDriverValueDecoder(
    zodDriverValueDecoder(
      array(object({ id: uuid(), details: grantDetailsSchema })),
    ),
  );
  const earlier = db
    .select({
      events:
        sql`jsonb_agg(jsonb_build_object('id', ${member.id}, 'details', ${member.details}) ORDER BY ${member.sequence})`.mapWith(
          decoder,
        ),
    })
    .from(member)
    .where(and(sameBatch, lt(member.sequence, auditEvents.sequence)));
  return {
    representative: sql`CASE WHEN ${eligible} THEN ${notExists(newer)} ELSE true END`,
    earlier: sql`CASE WHEN ${eligible} THEN (${earlier}) END`.mapWith(decoder),
  };
}

/** Apply the write policy to historical rows before limiting or paginating. */
function memberHistoryFilter() {
  return or(
    and(
      eq(auditEvents.type, "remote_device"),
      eq(auditEvents.action, "connection.accessed"),
      eq(auditEvents.actorType, "user"),
      isNull(auditEvents.runId),
      sql`${auditEvents.details}->>'operation' IN ('terminal', 'remote_desktop')`,
    ),
    successfulChanges(),
  );
}

function successfulChanges() {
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
        "account.default_changed",
        ...NODE_AUDIT_ACTIONS,
      ]),
      and(
        eq(auditEvents.actorType, "user"),
        isNull(auditEvents.runId),
        or(
          and(
            eq(auditEvents.action, "permission.changed"),
            hasAllowedGrant(auditEvents),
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

const AUDIT_PREVIEW_LIMIT = 3;

function auditFilters(query: AuditListQuery) {
  return and(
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
  );
}

function visibleHistory(
  db: ReadonlyDb,
  owner: { readonly orgId: string; readonly userId: string },
  representative: SQLWrapper,
  canPage: boolean,
  before: string | undefined,
) {
  const ownerWhere = and(
    eq(auditEvents.orgId, owner.orgId),
    eq(auditEvents.userId, owner.userId),
  );
  const history = and(ownerWhere, memberHistoryFilter(), representative);
  if (!canPage) {
    // Apply caller filters only within the preview, so even "until" cannot page back.
    return inArray(
      auditEvents.id,
      db
        .select({ id: auditEvents.id })
        .from(auditEvents)
        .where(history)
        .orderBy(desc(auditEvents.sequence))
        .limit(AUDIT_PREVIEW_LIMIT),
    );
  }
  if (!before) {
    return history;
  }
  const cursor = db
    .select({ sequence: auditEvents.sequence })
    .from(auditEvents)
    .where(and(ownerWhere, eq(auditEvents.id, before)))
    .limit(1);
  return and(history, sql`${auditEvents.sequence} < (${cursor})`);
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
  const plan = await set(loadOrgPlanCapabilities$, owner.orgId, signal);
  const canPage = plan?.planKey === "team" && plan.status === "active";
  if (!canPage && query.before) {
    return { status: 200 as const, body: { events: [], nextCursor: null } };
  }
  const db = get(db$);
  const batch = permissionBatch(db);
  const visible = visibleHistory(
    db,
    owner,
    batch.representative,
    canPage,
    query.before,
  );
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
      earlier: batch.earlier,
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
    .where(and(visible, auditFilters(query)))
    .orderBy(desc(auditEvents.sequence))
    .limit(canPage ? query.limit + 1 : query.limit);
  signal.throwIfAborted();
  const page = rows.slice(0, query.limit);
  return {
    status: 200 as const,
    body: {
      events: page.map(({ earlier, ...row }) => {
        const entry = { ...row, occurredAt: row.occurredAt.toISOString() };
        if (!earlier) {
          return { ...entry, details: auditDetailsSchema.parse(row.details) };
        }
        const details = grantDetailsSchema.parse(row.details);
        return {
          ...entry,
          details: {
            ...details,
            permissions: [
              ...earlier.flatMap((event) => {
                return event.details.permissions;
              }),
              ...details.permissions,
            ],
          },
          relatedEventIds: earlier.map((event) => {
            return event.id;
          }),
        };
      }),
      nextCursor:
        canPage && rows.length > query.limit ? (page.at(-1)?.id ?? null) : null,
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
