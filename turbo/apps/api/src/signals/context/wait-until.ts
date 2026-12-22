import { AsyncLocalStorage } from "node:async_hooks";
import { timeout } from "signal-timers";

import { env } from "../../lib/env";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { singleton } from "../../lib/singleton";
import { monotonicNow } from "../../lib/time";
import {
  acknowledgeDetachedForTest,
  detach,
  isAbortError,
  Mechanism,
  safeSync,
  settleIncludingAbort,
} from "../utils";

const shouldTrackWaitUntil = env("VITEST") === "true";

class WaitUntilTracker {
  pending = new Set<Promise<unknown>>();
}

const waitUntilTracker = singleton(() => {
  return new WaitUntilTracker();
});

function trackWaitUntilForTest(work: Promise<unknown>): void {
  if (!shouldTrackWaitUntil) {
    return;
  }

  const tracker = waitUntilTracker();
  tracker.pending.add(work);
  void work.then(
    () => {
      tracker.pending.delete(work);
    },
    () => {
      tracker.pending.delete(work);
    },
  );
}

interface WaitUntilTask {
  readonly task_id: number;
  readonly task_name: string;
  readonly duration_ms: number;
  readonly task_status: "pending" | "fulfilled" | "rejected";
}

const SLOW_TASK_MS = 5000;

// Observe the original promise without replacing it or imposing a deadline on it.
export function observeWaitUntilTask(
  name: string,
  taskId: number,
  work: Promise<unknown>,
  report: (task: WaitUntilTask) => void,
): void {
  const started = monotonicNow();
  const timer = new AbortController();
  function emit(status: WaitUntilTask["task_status"]) {
    safeSync(() => {
      report({
        task_id: taskId,
        task_name: name,
        duration_ms: Math.max(0, monotonicNow() - started),
        task_status: status,
      });
    });
  }
  timeout(
    () => {
      emit("pending");
    },
    SLOW_TASK_MS,
    { signal: timer.signal },
  );

  function finish(status: "fulfilled" | "rejected") {
    timer.abort();
    emit(status);
  }
  void work.then(
    () => {
      finish("fulfilled");
    },
    () => {
      finish("rejected");
    },
  );
}

interface WaitUntilLifecycle {
  readonly tasks: WaitUntilTask[];
  readonly onSlow: (task: WaitUntilTask) => void;
  taskCount: number;
  readonly pending: Promise<unknown>[];
}

export interface WaitUntilLifecycleResult {
  readonly taskCount: number;
  readonly tasks: readonly WaitUntilTask[];
  readonly failureCount: number;
}

const waitUntilLifecycle = singleton(() => {
  return new AsyncLocalStorage<WaitUntilLifecycle>();
});

function registerWaitUntil(work: Promise<unknown>): void {
  currentRequestRuntime()?.waitUntil(work);
  detach(work, Mechanism.WaitUntil);
  trackWaitUntilForTest(work);
}

/** Use a static operation name. Never include request data or identifiers. */
export function waitUntil(name: string, work: Promise<unknown>): void {
  const lifecycle = waitUntilLifecycle().getStore();
  if (lifecycle) {
    lifecycle.pending.push(work);
    const taskId = ++lifecycle.taskCount;
    observeWaitUntilTask(name, taskId, work, (task) => {
      if (task.task_status === "pending") {
        lifecycle.onSlow(task);
      } else {
        lifecycle.tasks.push(task);
      }
    });
  }
  registerWaitUntil(work);
}

/**
 * Observe handler completion and all waitUntil registrations without delaying
 * the response. Nested work must register before its owning task settles.
 */
export async function observeWaitUntilLifecycle(
  work: () => void | Promise<void>,
  onSlow: (task: WaitUntilTask) => void,
  onComplete: (result: WaitUntilLifecycleResult) => void | Promise<void>,
): Promise<void> {
  const lifecycle: WaitUntilLifecycle = {
    pending: [],
    tasks: [],
    onSlow,
    taskCount: 0,
  };
  const result = await waitUntilLifecycle().run(lifecycle, () => {
    return settleIncludingAbort(work);
  });

  // The foreground is still owned by the awaited HTTP handler. Register its
  // finalizer only once that work finishes, so background drains do not wait
  // for other requests whose foreground work is still in progress.
  // Register outside the request scope to exclude the observer's own delivery.
  registerWaitUntil(
    (async () => {
      let failureCount = 0;
      while (lifecycle.pending.length > 0) {
        const pending = lifecycle.pending.splice(0);
        const settled = await Promise.allSettled(pending);
        failureCount += settled.filter((result) => {
          return result.status === "rejected";
        }).length;
        // A background task can itself register more waitUntil work.
      }
      await onComplete({
        taskCount: lifecycle.taskCount,
        tasks: lifecycle.tasks,
        failureCount,
      });
    })(),
  );

  if (!result.ok) {
    throw result.error;
  }
}

export async function flushWaitUntilForTest(): Promise<void> {
  const errors: unknown[] = [];
  const tracker = waitUntilTracker();

  while (tracker.pending.size > 0) {
    const pending = [...tracker.pending];
    tracker.pending.clear();

    for (const promise of pending) {
      await promise.then(
        () => {},
        (error: unknown) => {
          if (!isAbortError(error)) {
            errors.push(error);
          }
        },
      );
      acknowledgeDetachedForTest(promise);
    }
  }

  if (errors.length > 0) {
    throw errors[0];
  }
}
