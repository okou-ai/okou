import type { SessionBackupRequest } from "@okouai/api-contracts/contracts/runner-session-backups";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { runnerState } from "@okouai/db/runtime/runner-state";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { command } from "ccstate";
import { and, eq, gt, inArray, isNotNull, isNull, ne, sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  isOfficialRunnerGroup,
  runnerReuseStateFreshAfter,
} from "./runner-reuse-preference";

export interface SessionBackupTarget {
  readonly orgId: string;
  readonly userId: string;
  readonly threadId: string;
  readonly sourceRunId: string;
}

// A Run owns its generation, but the host's shared disk survives a restart or
// upgrade. Authorize uploads for a live collector on the recorded producer host
// (running or draining), and authorize reads only for the assigned active Run.
export const resolveSessionBackupTarget$ = command(
  async (
    { get },
    input: SessionBackupRequest,
    signal: AbortSignal,
  ): Promise<SessionBackupTarget | null> => {
    const db = get(db$);
    const producer = lastThreadRunMeta;
    const freshAfter = runnerReuseStateFreshAfter(nowDate());
    const select = {
      threadId: chatThreads.id,
      orgId: chatThreads.orgId,
      userId: chatThreads.userId,
      sourceRunId: producer.lastRunId,
      runnerGroup: producer.runnerGroup,
    };
    const [row] =
      input.action === "read"
        ? await db
            .select(select)
            .from(activeAgentRuns)
            .innerJoin(
              chatThreads,
              and(
                eq(chatThreads.id, activeAgentRuns.chatThreadId),
                eq(chatThreads.orgId, activeAgentRuns.orgId),
                eq(chatThreads.userId, activeAgentRuns.userId),
              ),
            )
            .innerJoin(producer, eq(producer.chatThreadId, chatThreads.id))
            .innerJoin(runnerState, eq(runnerState.runnerId, input.runnerId))
            .where(
              and(
                eq(activeAgentRuns.runId, input.runId),
                eq(activeAgentRuns.status, "running"),
                isNull(activeAgentRuns.runnerCancellationMode),
                eq(activeAgentRuns.runnerId, runnerState.runnerId),
                eq(
                  activeAgentRuns.runnerHeartbeatGeneration,
                  runnerState.heartbeatGeneration,
                ),
                eq(activeAgentRuns.runnerGroup, runnerState.runnerGroup),
                sql`${activeAgentRuns.launchSnapshot}->>'runnerProfile' = ${input.profile}`,
                isNotNull(producer.lastRunId),
                eq(producer.runnerProfile, input.profile),
                eq(runnerState.runnerGroup, producer.runnerGroup),
                eq(runnerState.heartbeatGeneration, input.heartbeatGeneration),
                inArray(runnerState.mode, ["running", "draining"]),
                gt(runnerState.lastSeenAt, freshAfter),
              ),
            )
        : await db
            .select(select)
            .from(chatThreads)
            .innerJoin(producer, eq(producer.chatThreadId, chatThreads.id))
            .innerJoin(runnerState, eq(runnerState.runnerId, input.runnerId))
            .where(
              and(
                eq(chatThreads.id, input.threadId),
                eq(producer.lastRunId, input.sourceRunId),
                eq(producer.runnerProfile, input.profile),
                ne(producer.runnerHostname, ""),
                eq(runnerState.runnerGroup, producer.runnerGroup),
                eq(runnerState.runnerHostname, producer.runnerHostname),
                eq(runnerState.heartbeatGeneration, input.heartbeatGeneration),
                inArray(runnerState.mode, ["running", "draining"]),
                gt(runnerState.lastSeenAt, freshAfter),
              ),
            );
    signal.throwIfAborted();
    if (
      !row ||
      !row.sourceRunId ||
      !row.runnerGroup ||
      !isOfficialRunnerGroup(row.runnerGroup)
    ) {
      return null;
    }
    return {
      orgId: row.orgId,
      userId: row.userId,
      threadId: row.threadId,
      sourceRunId: row.sourceRunId,
    };
  },
);
