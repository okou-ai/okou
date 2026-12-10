import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { agentRuns } from "@okouai/db/runtime/agent-run";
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
    signal.throwIfAborted();
    return current !== undefined;
  },
);
