import { AsyncLocalStorage } from "node:async_hooks";
import type { ApiContinuation, WakeApiTask } from "../../lib/api-continuation";
import { singleton } from "../../lib/singleton";
import { monotonicNow } from "../../lib/time";
import { isAbortError, settleIncludingAbort } from "../utils";

type AdmitContinuations = (
  jobs: readonly ApiContinuation[],
  wake?: WakeApiTask,
) => Promise<void>;

/**
 * Per-invocation concurrency for speculative reads and disposable I/O only.
 * Start work alongside the critical path, observe rejection immediately and
 * join every branch before returning. Business delivery needs a durable owner.
 */
class RequestIO {
  constructor(
    readonly wake: WakeApiTask | undefined,
    private readonly admit: AdmitContinuations,
  ) {}

  readonly jobs: ApiContinuation[] = [];

  // A job is a data-only intent. The owner persists the batch before returning.
  enqueue(input: ApiContinuation) {
    this.jobs.push(input);
  }

  // A pending Run must be visible even while Runner dispatch is blocked.
  // Overlap the handoff with dispatch and join only the handoff at response.
  startActivation(
    input: Extract<ApiContinuation, { kind: "web-run-activation" }>,
  ) {
    this.hint(this.admit([input], this.wake));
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
  admit: AdmitContinuations,
  wake?: WakeApiTask,
  onComplete?: (metrics: InvocationMetrics) => Promise<void> | undefined,
): Promise<T> {
  const io = new RequestIO(wake, admit);
  return invocation().run(io, async () => {
    const result = await settleIncludingAbort(work);
    const joinStarted = monotonicNow();
    // Publish even when a later statement failed. A committed input, released
    // slot or admitted ingress can still need its own independent wake.
    const admission = await settleIncludingAbort(async () => {
      // Commit the initial batch without waiting on disposable I/O. The
      // second pass also captures intents registered by a joined branch.
      do {
        const jobs = io.jobs.splice(0);
        const [published] = await Promise.all([
          settleIncludingAbort(async () => {
            if (jobs.length) {
              await admit(jobs, wake);
            }
          }),
          io.drain(),
        ]);
        if (!published.ok) {
          throw published.error;
        }
      } while (io.jobs.length);
    });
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
    if (!admission.ok) {
      throw admission.error;
    }
    return result.value;
  });
}
