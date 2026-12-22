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

/**
 * Per-invocation concurrency for speculative reads and disposable I/O only.
 * Start work alongside the critical path, observe rejection immediately and
 * join every branch before returning. Business delivery needs a durable owner.
 */
class RequestIO {
  private readonly reads = new Set<Promise<unknown>>();
  private readonly pending: Promise<unknown>[] = [];
  private hintFailures = 0;
  private telemetryFailures = 0;

  get failures() {
    return { hints: this.hintFailures, telemetry: this.telemetryFailures };
  }

  prefetch(read: Promise<unknown>) {
    // The consumer still observes the original value or rejection. An unused
    // read (e.g. lost admission) must also finish before releasing its pool.
    const owner = waitUntilLifecycle().getStore()?.pickReads ?? this;
    if (!owner.reads.has(read)) {
      owner.reads.add(read);
      owner.pending.push(settleIncludingAbort(read));
    }
  }

  hint(publication: Promise<unknown>) {
    this.pending.push(this.observe("hint", publication));
  }

  telemetry(write: Promise<unknown>) {
    this.pending.push(this.observe("telemetry", write));
  }

  private async observe(kind: "hint" | "telemetry", work: Promise<unknown>) {
    const result = await settleIncludingAbort(work);
    if (!result.ok && !isAbortError(result.error)) {
      if (kind === "hint") {
        this.hintFailures++;
      } else {
        this.telemetryFailures++;
      }
    }
  }

  async drain(): Promise<void> {
    while (this.pending.length) {
      await Promise.all(this.pending.splice(0));
    }
    this.reads.clear();
  }
}

export function requestIO() {
  const scope = waitUntilLifecycle().getStore();
  if (!scope) {
    throw new Error("Request I/O outside an invocation");
  }
  return scope.lifecycle.io;
}

interface WaitUntilLifecycle {
  readonly io: RequestIO;
  readonly tasks: WaitUntilTask[];
  readonly onSlow: (task: WaitUntilTask) => void;
  taskCount: number;
  readonly pending: Promise<unknown>[];
}

export interface WaitUntilLifecycleResult {
  readonly taskCount: number;
  readonly tasks: readonly WaitUntilTask[];
  readonly failureCount: number;
  readonly joinTimeMs: number;
  readonly ioFailures: RequestIO["failures"];
}

const waitUntilLifecycle = singleton(() => {
  return new AsyncLocalStorage<{
    readonly lifecycle: WaitUntilLifecycle;
    readonly pickReads?: RequestIO;
  }>();
});

// A pick can overlap the response that published its queue head. Join its
// signer reads to the pick: holding the POST open for a cold signature can
// prevent the client from cancelling a pending Run.
export function joinPickReads<T>(pick: () => Promise<T>): Promise<T> {
  const scope = waitUntilLifecycle().getStore();
  if (!scope) {
    throw new Error("Queue pick outside an invocation");
  }
  const pickReads = new RequestIO();
  return waitUntilLifecycle().run({ ...scope, pickReads }, async () => {
    const result = await settleIncludingAbort(pick);
    await pickReads.drain();
    if (!result.ok) {
      throw result.error;
    }
    return result.value;
  });
}

function registerWaitUntil(work: Promise<unknown>): void {
  currentRequestRuntime()?.waitUntil(work);
  detach(work, Mechanism.WaitUntil);
  trackWaitUntilForTest(work);
}

/** Use a static operation name. Never include request data or identifiers. */
export function waitUntil(name: string, work: Promise<unknown>): void {
  const lifecycle = waitUntilLifecycle().getStore()?.lifecycle;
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
    io: new RequestIO(),
    pending: [],
    tasks: [],
    onSlow,
    taskCount: 0,
  };
  const result = await waitUntilLifecycle().run({ lifecycle }, () => {
    return settleIncludingAbort(work);
  });

  // Finish request-owned work even when the handler failed or was cancelled.
  const joinStarted = monotonicNow();
  await lifecycle.io.drain();
  const joinTimeMs = Math.max(0, monotonicNow() - joinStarted);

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
      // A legacy handler can start additional reads after the HTTP response.
      await lifecycle.io.drain();
      await onComplete({
        joinTimeMs,
        ioFailures: lifecycle.io.failures,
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
