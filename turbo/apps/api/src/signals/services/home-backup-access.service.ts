import {
  homeBackupScopeSchema,
  type HomeBackupRequest,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { runnerState } from "@okouai/db/runtime/runner-state";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { lastThreadRunMeta } from "@okouai/db/schema/last-thread-run-meta";
import { command } from "ccstate";
import { and, eq, exists, gt, isNull, sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  isOfficialRunnerGroup,
  runnerReuseKey,
  runnerReuseStateFreshAfter,
} from "./runner-reuse-preference";

// The fleet credential authenticates the host service. Bind its request to
// the assigned process. Older, cold Homes can fall outside heartbeat inventory.
export const resolveHomeBackupScope$ = command(
  async ({ get }, input: HomeBackupRequest, signal: AbortSignal) => {
    const db = get(db$);
    const producer = lastThreadRunMeta;
    const assignment =
      input.action === "read"
        ? exists(
            db
              .select({ id: activeAgentRuns.runId })
              .from(activeAgentRuns)
              .where(
                and(
                  eq(activeAgentRuns.runId, input.runId),
                  eq(activeAgentRuns.chatThreadId, chatThreads.id),
                  eq(activeAgentRuns.orgId, chatThreads.orgId),
                  eq(activeAgentRuns.userId, chatThreads.userId),
                  eq(activeAgentRuns.status, "running"),
                  isNull(activeAgentRuns.runnerCancellationMode),
                  eq(activeAgentRuns.runnerGroup, runnerState.runnerGroup),
                  eq(activeAgentRuns.runnerId, runnerState.runnerId),
                  eq(
                    activeAgentRuns.runnerHeartbeatGeneration,
                    runnerState.heartbeatGeneration,
                  ),
                  sql`${activeAgentRuns.launchSnapshot}->>'runnerProfile' = ${input.profile}`,
                  sql`${activeAgentRuns.launchSnapshot}->>'framework' = ${input.framework}`,
                ),
              ),
          )
        : and(
            eq(producer.runnerId, runnerState.runnerId),
            eq(
              producer.runnerHeartbeatGeneration,
              runnerState.heartbeatGeneration,
            ),
          );

    const [row] = await db
      .select({
        threadId: chatThreads.id,
        orgId: chatThreads.orgId,
        userId: chatThreads.userId,
        sourceRunId: producer.lastRunId,
        profile: producer.runnerProfile,
        runnerId: producer.runnerId,
        heartbeatGeneration: producer.runnerHeartbeatGeneration,
        runnerGroup: producer.runnerGroup,
      })
      .from(chatThreads)
      .innerJoin(producer, eq(producer.chatThreadId, chatThreads.id))
      .innerJoin(runnerState, eq(runnerState.runnerId, input.runnerId))
      .where(
        and(
          eq(chatThreads.id, input.threadId),
          eq(producer.lastRunId, input.sourceRunId),
          eq(producer.runnerProfile, input.profile),
          eq(runnerState.runnerGroup, producer.runnerGroup),
          eq(runnerState.heartbeatGeneration, input.heartbeatGeneration),
          gt(runnerState.lastSeenAt, runnerReuseStateFreshAfter(nowDate())),
          assignment,
        ),
      );
    signal.throwIfAborted();
    if (
      !row ||
      !row.runnerGroup ||
      !isOfficialRunnerGroup(row.runnerGroup) ||
      input.reuseKey !== runnerReuseKey(row.threadId) ||
      (input.action === "read" &&
        (input.userId !== row.userId || input.orgId !== row.orgId))
    ) {
      return null;
    }
    const scope = homeBackupScopeSchema.safeParse({
      ...row,
      reuseKey: input.reuseKey,
    });
    return scope.success ? scope.data : null;
  },
);
