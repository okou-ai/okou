import { apiTasks } from "@okouai/db/schema/api-task";
import { command } from "ccstate";
import { and, asc, eq, gt, inArray, isNull, lte, sql } from "drizzle-orm";
import {
  continuationSchema,
  type ApiContinuation,
  type WakeApiTask,
} from "../../lib/api-continuation";
import { logger } from "../../lib/log";
import { nowDateSql } from "../../lib/time";
import { rpcSignalHandler } from "../context/route";
import { runInvocation } from "../context/request-io";
import { writeDb$ } from "../external/db";
import { settle, settleIncludingAbort } from "../utils";
import { configureChatRunFinishedEventDispatcher$ } from "./chat-run-finished-event-registration.service";
import { decryptSecretValue } from "./crypto.utils";
import {
  envelope,
  operationKey,
  sealContinuation,
  singleAttemptKinds,
} from "./api-continuation-input";
import { dispatchContinuation$ } from "./api-continuation-dispatch.service";

const L = logger("api-continuation");
const kinds = continuationSchema.options.map((shape) => {
  return shape.shape.kind.value;
});

export const persistContinuations$ = command(
  async ({ set }, jobs: readonly ApiContinuation[], signal: AbortSignal) => {
    signal.throwIfAborted();
    const values = jobs.map(sealContinuation);
    return await set(writeDb$)
      .insert(apiTasks)
      .values(values)
      .onConflictDoNothing({ target: [apiTasks.kind, apiTasks.taskKey] })
      .returning({ id: apiTasks.taskKey });
  },
);

/** Wake an already committed task. The scheduled scan owns a missed wake. */
export async function wakeContinuation(id: string, wake?: WakeApiTask) {
  async function run() {
    const result = await execute(AbortSignal.timeout(90_000), id, wake);
    if (typeof result !== "string") {
      throw result.error;
    }
    return result;
  }
  if (!wake) {
    // Local servers and isolated previews have no private Workflow service.
    return run();
  }
  const outcome = await settleIncludingAbort(() => {
    return wake(id, run);
  });
  if (!outcome.ok) {
    L.warn("API task wake deferred to scheduled recovery");
  }
}

export async function admitContinuations(
  persist: (signal: AbortSignal) => Promise<readonly { id: string }[]>,
  wake?: WakeApiTask,
) {
  // A committed mutation needs its follow-up even after a disconnect. Give
  // the insert its own deadline, but keep it on the invocation's graph.
  const rows = await persist(AbortSignal.timeout(10_000));
  await Promise.all(
    rows.map(({ id }) => {
      return wakeContinuation(id, wake);
    }),
  );
}

function unfinished() {
  return and(isNull(apiTasks.completedAt), isNull(apiTasks.failedAt));
}

const claim$ = command(
  async ({ set }, key: string | undefined, signal: AbortSignal) => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const due = and(
      unfinished(),
      inArray(apiTasks.kind, kinds),
      lte(apiTasks.availableAt, nowDateSql()),
      key ? eq(apiTasks.taskKey, key) : undefined,
    );
    const next = db
      .$with("due_continuation")
      .as(
        db
          .select({ kind: apiTasks.kind, taskKey: apiTasks.taskKey })
          .from(apiTasks)
          .where(due)
          .orderBy(asc(apiTasks.availableAt), asc(apiTasks.taskKey))
          .limit(1)
          .for("update", { skipLocked: true }),
      );
    // An interrupted external publish or paid generation has an unknown
    // outcome. Retain a failed receipt for reconciliation, never repeat it.
    const exhausted = sql`${apiTasks.attempt} >= CASE WHEN ${inArray(apiTasks.kind, singleAttemptKinds)} THEN 1 ELSE 3 END`;
    const [row] = await db
      .with(next)
      .update(apiTasks)
      .set({
        attempt: sql`CASE WHEN ${exhausted} THEN ${apiTasks.attempt} ELSE ${apiTasks.attempt}+1 END`,
        availableAt: sql`${nowDateSql()} + interval '120 seconds'`,
        failedAt: sql`CASE WHEN ${exhausted} THEN ${nowDateSql()} END`,
        encryptedInput: sql`CASE WHEN NOT (${exhausted}) THEN ${apiTasks.encryptedInput} END`,
      })
      .from(next)
      .where(
        and(
          due,
          eq(apiTasks.kind, next.kind),
          eq(apiTasks.taskKey, next.taskKey),
        ),
      )
      .returning({
        kind: apiTasks.kind,
        key: apiTasks.taskKey,
        attempt: apiTasks.attempt,
        failed: apiTasks.failedAt,
        cipher: apiTasks.encryptedInput,
      });
    signal.throwIfAborted();
    return row;
  },
);

const consume$ = command(
  async (
    { set },
    key: string | undefined,
    wake: WakeApiTask | undefined,
    signal: AbortSignal,
  ) => {
    const task = await set(claim$, key, signal);
    signal.throwIfAborted();
    if (!task) {
      return "idle" as const;
    }
    if (task.failed || !task.cipher) {
      return "failed" as const;
    }
    const cipher = task.cipher;
    let settlementKey: string | undefined;
    const outcome = await settle(
      runInvocation(
        async () => {
          const stored = envelope.parse(JSON.parse(decryptSecretValue(cipher)));
          if (stored.key !== task.key || stored.input.kind !== task.kind) {
            throw new Error("Mismatched continuation");
          }
          if (wake && stored.input.kind === "terminal-delivery") {
            settlementKey = operationKey(
              "terminal-settlement",
              stored.input.runId,
            );
          }
          set(configureChatRunFinishedEventDispatcher$);
          await set(dispatchContinuation$, stored.input, signal);
        },
        (jobs) => {
          return admitContinuations((deadline) => {
            return set(persistContinuations$, jobs, deadline);
          }, wake);
        },
        wake,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!outcome.ok) {
      L.warn("API task attempt rejected", {
        kind: task.kind,
        attempt: task.attempt,
      });
      if (task.attempt < 3 && !singleAttemptKinds.includes(task.kind)) {
        return { status: "deferred", error: outcome.error } as const;
      }
    }
    const [receipt] = await set(writeDb$)
      .update(apiTasks)
      .set({
        encryptedInput: null,
        ...(outcome.ok
          ? { completedAt: nowDateSql() }
          : { failedAt: nowDateSql() }),
      })
      .where(
        and(
          unfinished(),
          eq(apiTasks.kind, task.kind),
          eq(apiTasks.taskKey, task.key),
          eq(apiTasks.attempt, task.attempt),
          gt(apiTasks.availableAt, nowDateSql()),
        ),
      )
      .returning({ attempt: apiTasks.attempt });
    signal.throwIfAborted();
    if (!receipt) {
      return "superseded" as const;
    }
    // Settlement was committed alongside delivery. Wake it after either
    // receipt so a rejected delivery never prevents billing reconciliation.
    if (settlementKey) {
      await wakeContinuation(settlementKey, wake);
      signal.throwIfAborted();
    }
    if (!outcome.ok) {
      return { status: "failed", error: outcome.error } as const;
    }
    return "completed" as const;
  },
);
const execute = rpcSignalHandler(consume$);

// RPC results are recorded in Workflow history. Expose the disposition only.
// A handled rejection must not look like an RPC failure and trigger an
// immediate retry against an already leased or settled row.
export async function consumeWorkflowContinuation(
  signal: AbortSignal,
  key?: string,
  wake?: WakeApiTask,
) {
  const result = await execute(signal, key, wake);
  return typeof result === "string" ? result : result.status;
}
