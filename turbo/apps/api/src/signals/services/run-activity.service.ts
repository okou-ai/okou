import { CANCELLATION_RECOVERY_STALE_AFTER_MS } from "@okouai/api-contracts/contracts/runners";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { activeAgentRuns } from "@okouai/db/runtime/active-agent-run";
import { command } from "ccstate";
import { and, asc, eq, exists, lt, notInArray, sql } from "drizzle-orm";
import { logger } from "../../lib/log";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import {
  publishChatThreadDetailChangedSafely,
  publishDesktopShellAuthorizationChangedSafely,
} from "../external/realtime";
import { settleIncludingAbort } from "../utils";
import { scheduleReleasedSlotPicks$ } from "./pick-chat-run.service";
import { runSlotReleasePlan } from "./agent-run-terminal-transition.service";

const log = logger("api:run-activity");

export const activityClock = sql`(statement_timestamp() AT TIME ZONE 'UTC')`;

const STALE_RELEASE_LIMIT = 500;

/**
 * A run that reached `running` keeps its active row after it turns terminal
 * until the runner reports completion. When the runner never does, release the
 * row once the run has been terminal and its sandbox silent for the
 * cancellation-recovery grace. A bounded read, then one atomic release
 * statement; the freed organizations are picked after it commits.
 */
export const releaseStaleTerminalActiveAgentRuns$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const staleBefore = new Date(
      nowDate().getTime() - CANCELLATION_RECOVERY_STALE_AFTER_MS,
    );
    const outcome = await settleIncludingAbort(
      (async () => {
        // Only terminal, silent rows enter the oldest-first bounded batch.
        // Filtering terminal status after LIMIT would let pending/running rows
        // starve a leaked thread slot indefinitely. The correlated PK lookup
        // avoids a JOIN or CTE and excludes terminal rows with a recent heartbeat.
        const silent = await db
          .select({
            runId: activeAgentRuns.runId,
            userId: activeAgentRuns.userId,
            chatThreadId: activeAgentRuns.chatThreadId,
          })
          .from(activeAgentRuns)
          .where(
            and(
              lt(activeAgentRuns.lastHeartbeatAt, staleBefore),
              exists(
                db
                  .select({ id: agentRuns.id })
                  .from(agentRuns)
                  .where(
                    and(
                      eq(agentRuns.id, activeAgentRuns.runId),
                      notInArray(agentRuns.status, ["pending", "running"]),
                      lt(agentRuns.completedAt, staleBefore),
                    ),
                  ),
              ),
            ),
          )
          .orderBy(
            asc(activeAgentRuns.lastHeartbeatAt),
            asc(activeAgentRuns.runId),
          )
          .limit(STALE_RELEASE_LIMIT);
        signal.throwIfAborted();
        if (silent.length === 0) {
          return { released: [], silent };
        }
        // Recheck the silence: a sandbox that resumed heartbeating since the
        // candidate read still has a runner and keeps its row.
        const releaseRunIds = silent.map((row) => {
          return row.runId;
        });
        const releaseCondition = lt(
          activeAgentRuns.lastHeartbeatAt,
          staleBefore,
        );
        const released = await (async () => {
          const plan = runSlotReleasePlan(releaseRunIds, releaseCondition);
          if (plan === null) {
            return [];
          }
          return await db
            .delete(plan.from)
            .where(plan.where)
            .returning(plan.returning);
        })();
        return { released, silent };
      })(),
    );
    signal.throwIfAborted();
    if (outcome.ok) {
      set(scheduleReleasedSlotPicks$, outcome.value.released, signal);
      // The released run's cancellation recovery barrier is over; open chat
      // threads re-read their detail.
      const releasedRunIds = new Set(
        outcome.value.released.map((slot) => {
          return slot.runId;
        }),
      );
      for (const row of outcome.value.silent) {
        if (row.chatThreadId !== null && releasedRunIds.has(row.runId)) {
          await publishChatThreadDetailChangedSafely(
            row.userId,
            row.chatThreadId,
          );
          signal.throwIfAborted();
          await publishDesktopShellAuthorizationChangedSafely(row.userId);
          signal.throwIfAborted();
        }
      }
      return;
    }
    const errorCode = safeSqlStateCode(outcome.error);
    log.warn(
      "Stale active run release failed",
      errorCode === undefined ? {} : { errorCode },
    );
  },
);
