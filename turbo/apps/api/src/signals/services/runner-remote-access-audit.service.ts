import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { sshConnections } from "@okouai/db/runtime/ssh-connection";
import { vncConnections } from "@okouai/db/schema/vnc-connection";
import { writeDb$ } from "../external/db";
import { auditDetailsSql, auditEventSql } from "./audit-event-sql";

/** Persist the actual JIT handoff decision without treating it as remote execution. */
export const recordRunnerRemoteAccessAudit$ = command(
  async (
    { set },
    input: {
      readonly runId: string;
      readonly connectionId: string;
      readonly runnerIdentity: {
        readonly runnerId: string;
        readonly heartbeatGeneration: number;
      };
    },
    kind: "ssh" | "vnc",
    resolved: boolean,
  ) => {
    const connection = kind === "ssh" ? sshConnections : vncConnections;
    const [recorded] = await set(writeDb$)
      .select({
        auditEventId: auditEventSql({
          orgId: agentRuns.orgId,
          userId: agentRuns.userId,
          runId: agentRuns.id,
          threadId: agentRuns.chatThreadId,
          type: "remote_device",
          action: "connection.accessed",
          source: "runner.remote.resolve",
          outcome: resolved ? "success" : "denied",
          deviceId: connection.remoteDeviceId,
          connectionId: connection.id,
          connectionKind: kind,
          details: auditDetailsSql({
            displayName: connection.displayName,
            ...(resolved ? {} : { reason: "access_unavailable" }),
          }),
        }).as("audit_event_id"),
      })
      .from(agentRuns)
      .innerJoin(
        connection,
        and(
          eq(connection.id, input.connectionId),
          eq(connection.orgId, agentRuns.orgId),
          eq(connection.userId, agentRuns.userId),
        ),
      )
      .where(
        and(
          eq(agentRuns.id, input.runId),
          eq(agentRuns.runnerId, input.runnerIdentity.runnerId),
          eq(
            agentRuns.runnerHeartbeatGeneration,
            input.runnerIdentity.heartbeatGeneration,
          ),
        ),
      )
      .limit(1);
    return recorded?.auditEventId ?? null;
  },
);
