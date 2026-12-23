import { AsyncLocalStorage } from "node:async_hooks";
import { singleton } from "../../lib/singleton";
import { monotonicNow } from "../../lib/time";
import { isAbortError, settleIncludingAbort } from "../utils";

/** Concurrent branches belong to the request, including nested publications. */
class RequestIO {
  private readonly required: Promise<
    Awaited<ReturnType<typeof settleIncludingAbort>>
  >[] = [];

  // Observe rejection immediately while allowing independent operations to overlap.
  // The HTTP handler joins all siblings before propagating the first failure.
  join(work: Promise<unknown>) {
    this.required.push(settleIncludingAbort(work));
  }

  async finishRequired() {
    let failure: { error: unknown } | undefined;
    while (this.required.length) {
      const batch = await Promise.all(this.required.splice(0));
      failure ??= batch.find((result) => {
        return !result.ok;
      });
    }
    if (failure) {
      throw failure.error;
    }
  }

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
    if (!this.reads.has(read)) {
      this.reads.add(read);
      this.pending.push(settleIncludingAbort(read));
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

const invocation = singleton(() => {
  return new AsyncLocalStorage<RequestIO>();
});

export function requestIO() {
  const scope = invocation().getStore();
  if (!scope) {
    throw new Error("Request I/O outside an invocation");
  }
  return scope;
}

export interface InvocationMetrics {
  readonly joinTimeMs: number;
  readonly ioFailures: RequestIO["failures"];
}

export function runInvocation<T>(
  work: () => Promise<T>,
  onComplete?: (metrics: InvocationMetrics) => Promise<void> | undefined,
): Promise<T> {
  const io = new RequestIO();
  return invocation().run(io, async () => {
    const result = await settleIncludingAbort(work);
    const joinStarted = monotonicNow();
    // A throwing handler can leave required work in flight. Always join it
    // before releasing the invocation, preserving the handler's own error.
    const joined = await settleIncludingAbort(io.finishRequired());
    await io.drain();
    if (onComplete) {
      await settleIncludingAbort(() => {
        return onComplete({
          joinTimeMs: Math.max(0, monotonicNow() - joinStarted),
          ioFailures: io.failures,
        });
      });
    }
    if (!result.ok) {
      throw result.error;
    }
    if (!joined.ok) {
      throw joined.error;
    }
    return result.value;
  });
}
