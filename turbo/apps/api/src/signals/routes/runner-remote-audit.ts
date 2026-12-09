import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { runnerRemoteAuditContract } from "@okouai/api-contracts/contracts/runner-remote-audit";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { auditEvents } from "@okouai/db/schema/audit-event";
import { runnerAuth$ } from "../auth/runner-auth";
import { authorization$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { writeDb$ } from "../external/db";
import {
  badRequestMessage,
  resourceUnavailable,
  notFound,
} from "../../lib/error";
import { nowDate } from "../../lib/time";
import { auditDetailsSql, auditEventSql } from "../services/audit-event-sql";
import type { RouteEntry } from "../route-entry";

const record$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = await set(runnerAuth$, get(authorization$), signal);
  if (!auth) {
    return {
      status: 401 as const,
      body: {
        error: { code: "UNAUTHORIZED", message: "Authentication required" },
      },
    };
  }
  if (auth.type !== "official-runner") {
    return resourceUnavailable("Official Runner required");
  }
  const body = await get(bodyResultOf(runnerRemoteAuditContract.record));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { runId } = get(pathParamsOf(runnerRemoteAuditContract.record));
  const event = body.data;
  if (
    !event.operation.startsWith(`${event.connectionKind}.`) ||
    new Date(event.occurredAt).getTime() > nowDate().getTime() + 60_000
  ) {
    return badRequestMessage("Invalid remote operation receipt");
  }
  const rows = await set(writeDb$)
    .select({
      id: agentRuns.id,
      auditEventId: auditEventSql({
        orgId: agentRuns.orgId,
        userId: agentRuns.userId,
        type: "remote_device",
        source: "runner.remote",
        action:
          event.operation === "vnc.session.start"
            ? "session.started"
            : event.operation === "vnc.session.close"
              ? "session.ended"
              : "operation.completed",
        runId: agentRuns.id,
        threadId: agentRuns.chatThreadId,
        deviceId: auditEvents.deviceId,
        connectionId: event.connectionId,
        connectionKind: event.connectionKind,
        sessionId: event.sessionId,
        outcome: event.success ? "success" : "failure",
        sourceEventId: `${runId}:remote:${event.eventId}`,
        occurredAt: sql`${event.occurredAt}::timestamptz AT TIME ZONE 'UTC'`,
        details: auditDetailsSql({
          displayName: sql`${auditEvents.details}->>'displayName'`,
          operation: event.operation,
          exitCode: event.exitCode ?? null,
        }),
      }).as("audit_event_id"),
    })
    .from(agentRuns)
    .innerJoin(
      auditEvents,
      and(
        eq(auditEvents.id, event.accessEventId),
        eq(auditEvents.orgId, agentRuns.orgId),
        eq(auditEvents.userId, agentRuns.userId),
        eq(auditEvents.runId, agentRuns.id),
        eq(auditEvents.connectionId, event.connectionId),
        eq(auditEvents.connectionKind, event.connectionKind),
        eq(auditEvents.action, "connection.accessed"),
        eq(auditEvents.outcome, "success"),
      ),
    )
    .where(
      and(
        eq(agentRuns.id, runId),
        eq(agentRuns.runnerId, event.runnerIdentity.runnerId),
        eq(
          agentRuns.runnerHeartbeatGeneration,
          event.runnerIdentity.heartbeatGeneration,
        ),
      ),
    )
    .limit(1);
  signal.throwIfAborted();
  return rows.length === 0
    ? notFound("Remote operation owner unavailable")
    : { status: 204 as const, body: undefined };
});

export const runnerRemoteAuditRoutes: readonly RouteEntry[] = [
  { route: runnerRemoteAuditContract.record, handler: record$ },
];
