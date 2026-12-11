import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { runnerRemoteAuditContract } from "@okouai/api-contracts/contracts/runner-remote-audit";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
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
  // Draining Runners can still submit receipts from a preceding API handoff.
  // Validate their original authority without recording ordinary operations.
  const rows = await set(writeDb$)
    .select({
      id: activeAgentRuns.runId,
    })
    .from(activeAgentRuns)
    .innerJoin(
      auditEvents,
      and(
        eq(auditEvents.id, event.accessEventId),
        eq(auditEvents.orgId, activeAgentRuns.orgId),
        eq(auditEvents.userId, activeAgentRuns.userId),
        eq(auditEvents.runId, activeAgentRuns.runId),
        eq(auditEvents.connectionId, event.connectionId),
        eq(auditEvents.connectionKind, event.connectionKind),
        eq(auditEvents.action, "connection.accessed"),
        eq(auditEvents.outcome, "success"),
      ),
    )
    .where(
      and(
        eq(activeAgentRuns.runId, runId),
        eq(activeAgentRuns.runnerId, event.runnerIdentity.runnerId),
        eq(
          activeAgentRuns.runnerHeartbeatGeneration,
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
