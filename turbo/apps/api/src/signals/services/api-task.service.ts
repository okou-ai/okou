import { apiTasks } from "@okouai/db/schema/api-task";
import { command } from "ccstate";
import { and, asc, eq, gt, isNull, lte, sql } from "drizzle-orm";

import { nowDateSql } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import { monitorChatEventQueue$ } from "./cron-monitor-chat-event-queue.service";

const monitor = "monitor-chat-event-queue";
const maxAttempts = 3;

function occurrenceKey(scheduledTime: number) {
  if (!Number.isSafeInteger(scheduledTime) || scheduledTime <= 0) {
    throw new Error("Invalid monitor schedule time");
  }
  return new Date(scheduledTime).toISOString();
}

// The schedule is the operation identity. Retrying admission after a lost
// response must preserve an existing attempt, including a terminal receipt.
export const admitQueueMonitor$ = command(
  async ({ set }, scheduledTime: number, signal: AbortSignal) => {
    signal.throwIfAborted();
    const taskKey = occurrenceKey(scheduledTime);
    const [created] = await set(writeDb$)
      .insert(apiTasks)
      .values({ kind: monitor, taskKey })
      .onConflictDoNothing({ target: [apiTasks.kind, apiTasks.taskKey] })
      .returning({ taskKey: apiTasks.taskKey });
    signal.throwIfAborted();
    return created ? ("admitted" as const) : ("duplicate" as const);
  },
);

function unfinishedMonitor() {
  return and(
    eq(apiTasks.kind, monitor),
    isNull(apiTasks.completedAt),
    isNull(apiTasks.failedAt),
  );
}

const claimQueueMonitor$ = command(
  async ({ set }, scheduledTime: number | undefined) => {
    const db = set(writeDb$);
    const due = and(
      unfinishedMonitor(),
      lte(apiTasks.availableAt, nowDateSql()),
    );
    const oldest = db
      .select({ taskKey: apiTasks.taskKey })
      .from(apiTasks)
      .where(due)
      .orderBy(asc(apiTasks.availableAt), asc(apiTasks.taskKey))
      .limit(1);

    // Recheck eligibility on the UPDATE itself. A concurrent winner may have
    // moved the same candidate into the future since this statement began.
    // A crash on the final attempt also needs a durable failure outcome.
    const exhausted = sql`${apiTasks.attempt} >= ${maxAttempts}`;
    const [task] = await db
      .update(apiTasks)
      .set({
        attempt: sql`CASE WHEN ${exhausted} THEN ${apiTasks.attempt} ELSE ${apiTasks.attempt} + 1 END`,
        availableAt: sql`${nowDateSql()} + interval '60 seconds'`,
        failedAt: sql`CASE WHEN ${exhausted} THEN ${nowDateSql()} END`,
      })
      .where(
        and(
          due,
          eq(
            apiTasks.taskKey,
            scheduledTime === undefined ? oldest : occurrenceKey(scheduledTime),
          ),
        ),
      )
      .returning({
        taskKey: apiTasks.taskKey,
        attempt: apiTasks.attempt,
        failedAt: apiTasks.failedAt,
      });
    return task;
  },
);

export const runQueueMonitor$ = command(
  async ({ set }, scheduledTime: number | undefined, signal: AbortSignal) => {
    signal.throwIfAborted();
    const task = await set(claimQueueMonitor$, scheduledTime);
    signal.throwIfAborted();
    if (!task) {
      return "idle" as const;
    }
    if (task.failedAt !== null) {
      return "failed" as const;
    }

    // Only the read-only monitor is eligible here. A timeout cannot establish
    // whether an external effect occurred, so it must never enter this retry loop.
    const result = await settle(set(monitorChatEventQueue$, signal), signal);
    signal.throwIfAborted();
    if (!result.ok && task.attempt < maxAttempts) {
      // The next scheduled scan will see the row again at availableAt.
      return "deferred" as const;
    }
    const [receipt] = await set(writeDb$)
      .update(apiTasks)
      .set(
        result.ok ? { completedAt: nowDateSql() } : { failedAt: nowDateSql() },
      )
      .where(
        and(
          unfinishedMonitor(),
          eq(apiTasks.taskKey, task.taskKey),
          eq(apiTasks.attempt, task.attempt),
          gt(apiTasks.availableAt, nowDateSql()),
        ),
      )
      .returning({ taskKey: apiTasks.taskKey });
    signal.throwIfAborted();
    if (!receipt) {
      return "superseded" as const;
    }
    return result.ok ? ("completed" as const) : ("failed" as const);
  },
);
