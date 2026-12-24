import { sql, type SQLWrapper } from "drizzle-orm";
import {
  bigint,
  check,
  index,
  jsonb,
  pgTable,
  text,
  timestamp,
  uniqueIndex,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";
import type { AuditEventDetails } from "../jsonb-contracts/audit-event";
import type {
  AuditAction,
  AuditEvent,
  AuditType,
} from "@okouai/api-contracts/contracts/audit-events";

// Keep the predicate literal so even generic plans can use the partial index.
export function successfulComputerAccess(event: {
  type: SQLWrapper;
  action: SQLWrapper;
  outcome: SQLWrapper;
  actorType: SQLWrapper;
  runId: SQLWrapper;
  details: SQLWrapper;
}) {
  return sql`${event.type} = 'remote_device' AND ${event.action} = 'connection.accessed'
    AND ${event.outcome} = 'success' AND ${event.actorType} = 'user' AND ${event.runId} IS NULL
    AND ${event.details}->>'operation' IN ('terminal', 'remote_desktop')`;
}

// Identities are historical references, intentionally without cascading foreign keys.
export const auditEvents = pgTable(
  "audit_events",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    sequence: bigint("sequence", { mode: "bigint" })
      .generatedAlwaysAsIdentity()
      .notNull(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    type: varchar("type", { length: 32 }).$type<AuditType>().notNull(),
    action: varchar("action", { length: 64 }).$type<AuditAction>().notNull(),
    outcome: varchar("outcome", { length: 16 })
      .$type<"success" | "failure" | "denied">()
      .notNull(),
    actorType: varchar("actor_type", { length: 16 })
      .$type<"user" | "agent" | "system">()
      .notNull(),
    actorUserId: text("actor_user_id"),
    connectorSlug: varchar("connector_slug", { length: 64 }),
    customConnectorId: uuid("custom_connector_id"),
    accountId: uuid("account_id"),
    deviceId: uuid("device_id"),
    connectionId: uuid("connection_id"),
    connectionKind: varchar("connection_kind", { length: 16 }).$type<
      NonNullable<AuditEvent["connectionKind"]>
    >(),
    threadId: uuid("thread_id"),
    runId: uuid("run_id"),
    sessionId: text("session_id"),
    requestId: uuid("request_id"),
    source: text("source").notNull(),
    sourceEventId: text("source_event_id"),
    details: jsonb("details").$type<AuditEventDetails>().notNull().default({}),
    occurredAt: timestamp("occurred_at")
      .default(sql`clock_timestamp()`)
      .notNull(),
  },
  (t) => {
    return [
      index("idx_audit_events_owner_sequence").on(
        t.orgId,
        t.userId,
        t.sequence,
      ),
      index("idx_audit_events_request_sequence")
        .on(t.requestId, t.sequence)
        .where(sql`${t.requestId} IS NOT NULL`),
      index("idx_audit_events_account").on(
        t.orgId,
        t.userId,
        t.accountId,
        t.sequence,
      ),
      index("idx_audit_events_device").on(
        t.orgId,
        t.userId,
        t.deviceId,
        t.sequence,
      ),
      index("idx_audit_events_computer_access")
        .on(t.orgId, t.userId, t.deviceId, t.occurredAt.desc())
        .where(successfulComputerAccess(t)),
      index("idx_audit_events_thread").on(
        t.orgId,
        t.userId,
        t.threadId,
        t.sequence,
      ),
      uniqueIndex("uq_audit_events_source").on(
        t.orgId,
        t.userId,
        t.sourceEventId,
      ),
      check(
        "chk_audit_events_type",
        sql`${t.type} IN ('connector', 'remote_device', 'security')`,
      ),
      check(
        "chk_audit_events_outcome",
        sql`${t.outcome} IN ('success', 'failure', 'denied')`,
      ),
      check(
        "chk_audit_events_actor",
        sql`${t.actorType} IN ('user', 'agent', 'system')`,
      ),
      check(
        "chk_audit_events_details",
        sql`jsonb_typeof(${t.details}) = 'object'`,
      ),
    ];
  },
);
