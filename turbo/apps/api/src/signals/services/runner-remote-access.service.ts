import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { sshConnections } from "@okouai/db/runtime/ssh-connection";
import { vncConnections } from "@okouai/db/schema/vnc-connection";
import { writeDb$ } from "../external/db";

/** Recheck the handoff owner after credential decryption without recording access. */
export const isRunnerRemoteConnectionCurrent$ = command(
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
    signal: AbortSignal,
  ) => {
    const connection = kind === "ssh" ? sshConnections : vncConnections;
    const [current] = await set(writeDb$)
      .select({
        id: connection.id,
      })
      .from(activeAgentRuns)
      .innerJoin(
        connection,
        and(
          eq(connection.id, input.connectionId),
          eq(connection.orgId, activeAgentRuns.orgId),
          eq(connection.userId, activeAgentRuns.userId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, input.runId),
          eq(activeAgentRuns.runnerId, input.runnerIdentity.runnerId),
          eq(
            activeAgentRuns.runnerHeartbeatGeneration,
            input.runnerIdentity.heartbeatGeneration,
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return current !== undefined;
  },
);
