import {
  SESSION_BACKUP_OBSOLETE,
  type SessionBackupRequest,
} from "@okouai/api-contracts/contracts/runner-session-backups";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { runnerState } from "@okouai/db/runtime/runner-state";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { command } from "ccstate";
import {
  and,
  eq,
  gt,
  inArray,
  isNotNull,
  isNull,
  ne,
  or,
  sql,
} from "drizzle-orm";
import { httpError, notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  isOfficialRunnerGroup,
  runnerReuseStateFreshAfter,
} from "./runner-reuse-preference";

export const unavailableSessionBackup = notFound("Session backup unavailable");
const obsolete = httpError(
  404,
  SESSION_BACKUP_OBSOLETE,
  "Session backup unavailable",
);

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
  ): Promise<
    SessionBackupTarget | typeof unavailableSessionBackup | typeof obsolete
  > => {
    const db = get(db$);
    const producer = lastThreadRunMeta;
    const freshAfter = runnerReuseStateFreshAfter(nowDate());
    const select = {
      threadId: chatThreads.id,
      orgId: chatThreads.orgId,
      userId: chatThreads.userId,
      sourceRunId: producer.lastRunId,
      runnerGroup: runnerState.runnerGroup,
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
            // Anchor the observation on a live collector. A deleted Thread
            // and a different producer both retire this copy in one snapshot.
            .select(select)
            .from(runnerState)
            .leftJoin(chatThreads, eq(chatThreads.id, input.threadId))
            .leftJoin(producer, eq(producer.chatThreadId, chatThreads.id))
            .where(
              and(
                eq(runnerState.runnerId, input.runnerId),
                eq(runnerState.heartbeatGeneration, input.heartbeatGeneration),
                inArray(runnerState.mode, ["running", "draining"]),
                gt(runnerState.lastSeenAt, freshAfter),
                or(
                  isNull(chatThreads.id),
                  ne(producer.lastRunId, input.sourceRunId),
                  and(
                    eq(producer.runnerProfile, input.profile),
                    ne(producer.runnerHostname, ""),
                    eq(runnerState.runnerGroup, producer.runnerGroup),
                    eq(runnerState.runnerHostname, producer.runnerHostname),
                  ),
                ),
              ),
            );
    signal.throwIfAborted();
    if (!row || !isOfficialRunnerGroup(row.runnerGroup)) {
      return unavailableSessionBackup;
    }
    if (
      input.action === "upload" &&
      (!row.threadId ||
        (row.sourceRunId &&
          row.sourceRunId !== input.sourceRunId.toLowerCase()))
    ) {
      return obsolete;
    }
    if (!row.threadId || !row.sourceRunId || !row.orgId || !row.userId) {
      return unavailableSessionBackup;
    }
    return {
      orgId: row.orgId,
      userId: row.userId,
      threadId: row.threadId,
      sourceRunId: row.sourceRunId,
    };
  },
);
