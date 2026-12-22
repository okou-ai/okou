import { apiTasks } from "@okouai/db/schema/api-task";
import { command } from "ccstate";
import { and, asc, eq, gt, inArray, isNull, lte, sql } from "drizzle-orm";

import { nowDateSql } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { joinAllInOrder, settle } from "../utils";
import { monitorChatEventQueue$ } from "./cron-monitor-chat-event-queue.service";
import { publishGetStartedTaskRefresh$ } from "./get-started-task-facts.service";
import { workflowProgressKind } from "./workflow-task-events";

const monitor = "monitor-chat-event-queue";
type TaskKind = typeof monitor | typeof workflowProgressKind;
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

function unfinished(kind: TaskKind) {
  return and(
    eq(apiTasks.kind, kind),
    isNull(apiTasks.completedAt),
    isNull(apiTasks.failedAt),
  );
}

const claimTasks$ = command(
  async ({ set }, kind: TaskKind, scheduledTime?: number) => {
    const db = set(writeDb$);
    const due = and(unfinished(kind), lte(apiTasks.availableAt, nowDateSql()));
    const oldest = db
      .select({ taskKey: apiTasks.taskKey })
      .from(apiTasks)
      .where(due)
      .orderBy(asc(apiTasks.availableAt), asc(apiTasks.taskKey))
      .limit(kind === monitor ? 1 : 8)
      .for("update", { skipLocked: true });

    // Recheck eligibility on the UPDATE itself. A concurrent winner may have
    // moved the same candidate into the future since this statement began.
    // A crash on the final attempt also needs a durable failure outcome.
    const exhausted = sql`${apiTasks.attempt} >= ${maxAttempts}`;
    return await db
      .update(apiTasks)
      .set({
        attempt: sql`CASE WHEN ${exhausted} THEN ${apiTasks.attempt} ELSE ${apiTasks.attempt} + 1 END`,
        availableAt: sql`${nowDateSql()} + interval '60 seconds'`,
        failedAt: sql`CASE WHEN ${exhausted} THEN ${nowDateSql()} END`,
      })
      .where(
        and(
          due,
          scheduledTime === undefined
            ? inArray(apiTasks.taskKey, oldest)
            : eq(apiTasks.taskKey, occurrenceKey(scheduledTime)),
        ),
      )
      .returning({
        taskKey: apiTasks.taskKey,
        attempt: apiTasks.attempt,
        failedAt: apiTasks.failedAt,
      });
  },
);

type Claim = Pick<
  typeof apiTasks.$inferSelect,
  "taskKey" | "attempt" | "failedAt"
>;

const consumeTask$ = command(
  async ({ set }, kind: TaskKind, task: Claim, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (task.failedAt !== null) {
      return "failed" as const;
    }

    // Repeating a read or a client cache invalidation is safe after a lost
    // acknowledgement. No charge, notification or Run dispatch belongs here.
    const result = await settle<unknown>(
      kind === monitor
        ? set(monitorChatEventQueue$, signal)
        : set(publishGetStartedTaskRefresh$, task.taskKey, signal),
      signal,
    );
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
          unfinished(kind),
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

export const runQueueMonitor$ = command(
  async ({ set }, scheduledTime: number | undefined, signal: AbortSignal) => {
    signal.throwIfAborted();
    const [task] = await set(claimTasks$, monitor, scheduledTime);
    signal.throwIfAborted();
    return task
      ? await set(consumeTask$, monitor, task, signal)
      : ("idle" as const);
  },
);

export const runWorkflowProgress$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const tasks = await set(claimTasks$, workflowProgressKind);
    signal.throwIfAborted();
    if (!tasks.length) {
      return "idle" as const;
    }
    const outcomes = await joinAllInOrder(
      tasks.map((task) => {
        return set(consumeTask$, workflowProgressKind, task, signal);
      }),
      signal,
    );
    if (outcomes.includes("failed")) {
      return "failed" as const;
    }
    if (outcomes.includes("deferred")) {
      return "deferred" as const;
    }
    return outcomes.includes("superseded")
      ? ("superseded" as const)
      : ("completed" as const);
  },
);
