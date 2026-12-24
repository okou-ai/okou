import { command, state, type Command } from "ccstate";
import { delay, timeout } from "signal-timers";
import { IN_VITEST } from "../env.ts";
import { now, readTestMonotonicClock } from "../lib/time.ts";
import { ApiError } from "../lib/api-error.ts";
import { fetchFailureContext } from "../lib/network-error.ts";
import { sentryLogContext } from "../lib/sentry-log-context.ts";
import { logger } from "./log.ts";

const L = logger("Promise");

export const NEVER_RESOLVED_PROMISE: Promise<never> =
  Promise.withResolvers<never>().promise;

export enum Reason {
  DomCallback = "dom_callback",
  Entrance = "entrance",
  Deferred = "deferred",
  Daemon = "daemon",
}

/** Private bookkeeping shared by detach() and clearAllDetached(). */
class PromiseTracker {
  readonly collected = new Map<
    Promise<void>,
    { readonly reason: Reason; readonly description?: string }
  >();
}

const tracker = new PromiseTracker();

/** Report a failure that no caller awaits: detached work and loop rounds. */
function reportUnawaitedRejection(error: unknown, reason: Reason): void {
  if (!isAbortError(error) && !(error instanceof ApiError && error.expected)) {
    const message = `Detached promise rejected [${reason}]`;
    if (fetchFailureContext(error)) {
      L.error(
        message,
        error,
        sentryLogContext({ tags: { "promise.phase": reason } }),
      );
    } else {
      L.error(message, error);
    }
  }
}

export function detach<T>(
  promise: T | Promise<T>,
  reason: Reason,
  description?: string,
): void {
  L.debug("Detach promise", reason, description);

  const isPromise = promise instanceof Promise;
  let silencePromise: Promise<void> | undefined;

  if (isPromise) {
    // This instance is necessary because detach itself is a controlled way to generate a floating promise.
    // oxlint-disable-next-line promise/prefer-await-to-then
    silencePromise = Promise.resolve(promise).then(
      () => {},
      (error: unknown) => {
        reportUnawaitedRejection(error, reason);
      },
    );
  }

  if (IN_VITEST && silencePromise) {
    tracker.collected.set(silencePromise, { reason, description });
  }
}

/** Shared test setup drains detached work after testContext aborts its lifetimes. */
export async function clearAllDetached(): Promise<void> {
  for (const [promise, { reason, description }] of tracker.collected) {
    L.debug(`Await promise: ${reason} ${description ?? ""}`);
    await promise;
    tracker.collected.delete(promise);
  }
}

export const isAbortError = (error: unknown): boolean => {
  if (
    (error instanceof Error || error instanceof DOMException) &&
    error.name === "AbortError"
  ) {
    return true;
  }

  if (
    typeof error === "object" &&
    error !== null &&
    "reason" in error &&
    error.reason instanceof Error &&
    error.reason.name === "AbortError"
  ) {
    return true;
  }

  return false;
};

export function throwIfAbort(e: unknown) {
  if (isAbortError(e)) {
    throw e;
  }
}

/**
 * Parse JSON with a fallback value for untrusted input (e.g. localStorage).
 * Re-throws abort errors; swallows parse errors and returns `fallback`.
 */
export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

export function isNonArrayRecord(
  value: unknown,
): value is Record<string, unknown> {
  return isRecord(value) && !Array.isArray(value);
}

export function jsonParseOr<T>(value: string, fallback: T): T {
  // We must use this approach to silence the exception here. This is because
  // the function itself is designed to help the caller avoid having to handle
  // the try-catch block manually.
  // eslint-disable-next-line no-restricted-syntax
  try {
    return JSON.parse(value) as T;
  } catch (error) {
    throwIfAbort(error);
    return fallback;
  }
}

/**
 * Best-effort wrapper: await `p` and swallow non-abort errors.
 * Use for prefetch or fire-and-forget operations where failure is acceptable.
 * AbortError propagates — either from `p` itself or from `signal` if one is
 * passed — so a cancelled request never returns silently as if the work
 * succeeded.
 */
export async function bestEffort(
  p: Promise<unknown>,
  signal?: AbortSignal,
): Promise<void> {
  // eslint-disable-next-line no-restricted-syntax
  try {
    await p;
    signal?.throwIfAborted();
  } catch (error) {
    throwIfAbort(error);
    signal?.throwIfAborted();
  }
}

/**
 * Legacy-only helper: await `p` and return undefined on non-abort rejection.
 * If supplied, `onError` runs before resolving. Abort propagates.
 * Do not introduce new usage; propagate failures and derive UI from loadables.
 * See docs/app/signals/tapError.md.
 */
export async function tapError<T>(
  p: Promise<T>,
  onError?: (error: unknown) => unknown,
): Promise<T | undefined> {
  // eslint-disable-next-line no-restricted-syntax
  try {
    return await p;
  } catch (error) {
    throwIfAbort(error);
    await onError?.(error);
    return undefined;
  }
}

/**
 * Await a promise or invoke a factory and call `fn` on any rejection (including
 * synchronous throws and abort), then re-throw. Reserved for explicitly reviewed
 * infrastructure boundaries; see docs/app/signals/onRejection.md. Application
 * request state belongs to the operation's loadable, not a failure callback.
 * If `fn` rejects, its error replaces the original rejection. `fn` runs on abort
 * by design, so `ccstate/no-catch-abort` cannot apply to this implementation.
 */
export async function onRejection<T>(
  operation: Promise<T> | (() => Promise<T> | T),
  fn: (error: unknown) => unknown,
): Promise<T> {
  // eslint-disable-next-line no-restricted-syntax
  try {
    return await (typeof operation === "function" ? operation() : operation);
  } catch (error) {
    await fn(error);
    throw error;
  }
}

type Settled<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly error: unknown };

/**
 * Settle an operation into a discriminated union. A factory also catches
 * synchronous failures before a promise exists. Abort errors propagate (re-throw),
 * either from the operation itself or from `signal` if one is passed — so the returned
 * union is guaranteed to never represent a cancellation. Use as a
 * `.then(onOk, onErr)` replacement when the caller needs to map both
 * branches to a value rather than swallow the error.
 */
export async function settle<T>(
  operation: Promise<T> | (() => T | Promise<T>),
  signal?: AbortSignal,
): Promise<Settled<T>> {
  // eslint-disable-next-line no-restricted-syntax
  try {
    const value = await (typeof operation === "function"
      ? operation()
      : operation);
    signal?.throwIfAborted();
    return { ok: true, value };
  } catch (error) {
    throwIfAbort(error);
    signal?.throwIfAborted();
    return { ok: false, error };
  }
}

export async function withCleanup<T>(
  promise: Promise<T>,
  cleanup: () => void | Promise<void>,
): Promise<T> {
  // Centralizes command cleanup that must preserve the original promise result.
  // eslint-disable-next-line no-restricted-syntax -- helper preserves rejection while guaranteeing cleanup
  try {
    return await promise;
  } finally {
    await cleanup();
  }
}

const MAX_LOOP_COUNT_IN_TEST = 100;
// A round that fails before reaching its own wait must not retry in a spin.
const FAILED_LOOP_ROUND_MIN_DELAY_MS = 1000;

type LoopBody<Result = boolean> = (
  signal: AbortSignal,
) => Promise<Result> | Result;
type WaitLoopResult = boolean | { readonly nextIntervalMs: number };

interface LoopOptions {
  /** Keep an intentionally owner-lived loop paced in tests until its signal aborts. */
  testIntervalMs?: number;
}

/**
 * Start an owner-scoped background loop; completion is tracked by detach.
 * Like setInterval, a failed round does not stop the loop: it is reported the
 * way detached work is, and the next round runs on schedule. Only
 * cancellation ends the loop early.
 */
export function setLoop(
  loopBody: LoopBody,
  interval: number,
  signal: AbortSignal,
  options: LoopOptions = {},
): void {
  detach(
    internalSetLoop(loopBody, interval, signal, options, "continue"),
    Reason.Daemon,
    "loop",
  );
}

/**
 * Wait until the body returns true. A pending round can supply its next
 * interval when the server changes the poll rate or the deadline is closer.
 * Failures and cancellation propagate to the caller.
 */
export function waitLoopUntil(
  loopBody: LoopBody<WaitLoopResult>,
  interval: number,
  signal: AbortSignal,
  options: LoopOptions = {},
): Promise<void> {
  return internalSetLoop(loopBody, interval, signal, options, "propagate");
}

async function internalSetLoop(
  loopBody: LoopBody<WaitLoopResult>,
  interval: number,
  signal: AbortSignal,
  options: LoopOptions,
  onFailure: "continue" | "propagate",
): Promise<void> {
  let loopCount = 0;
  while (!signal.aborted) {
    if (
      IN_VITEST &&
      options.testIntervalMs === undefined &&
      loopCount++ > MAX_LOOP_COUNT_IN_TEST
    ) {
      throw new Error(
        `setLoop: infinite loop detected — exceeded ${MAX_LOOP_COUNT_IN_TEST} iterations in test`,
      );
    }

    // Each round awaits its body exactly once, so a loop's ordering against
    // other work does not depend on how failures are handled.
    let result: WaitLoopResult;
    if (onFailure === "propagate") {
      result = await loopBody(signal);
    } else {
      // eslint-disable-next-line no-restricted-syntax -- a failed round is reported like detached work; the loop continues on schedule
      try {
        result = await loopBody(signal);
      } catch (error) {
        throwIfAbort(error);
        reportUnawaitedRejection(error, Reason.Daemon);
        result = {
          nextIntervalMs: Math.max(interval, FAILED_LOOP_ROUND_MIN_DELAY_MS),
        };
      }
    }
    if (result === true) {
      return;
    }
    const nextInterval = result === false ? interval : result.nextIntervalMs;
    // Yield in tests so observable UI updates can render between iterations.
    await delay(IN_VITEST ? (options.testIntervalMs ?? 0) : nextInterval, {
      signal,
    });
  }
}

/** Bound even an uncancellable step without aborting a completed request. */
export async function requestWithDeadline<T>(
  request: (signal: AbortSignal) => Promise<T>,
  ms: number,
  owner: AbortSignal,
): Promise<T> {
  owner.throwIfAborted();
  const deadline = new AbortController();
  const signal = AbortSignal.any([owner, deadline.signal]);
  const timer = new AbortController();
  const waiting = AbortSignal.any([signal, timer.signal]);
  // A request held by a test must stay pending until the test advances time.
  const clock = IN_VITEST ? readTestMonotonicClock() : undefined;
  function schedule() {
    if (clock && readTestMonotonicClock().now < clock.now + ms) {
      clock.onNextWrite(() => {
        schedule();
      }, waiting);
      return;
    }
    timeout(
      () => {
        deadline.abort(new DOMException("signal timed out", "TimeoutError"));
      },
      IN_VITEST ? 0 : ms,
      { signal: waiting },
    );
  }
  schedule();
  using _cleanup = {
    [Symbol.dispose]() {
      timer.abort();
    },
  };
  const aborted = createDeferredPromise<never>({ rejection: "owner" }, waiting);
  return await Promise.race([request(signal), aborted.promise]);
}

export function resetSignal(): Command<AbortSignal, AbortSignal[]> {
  const controller$ = state<AbortController | undefined>(undefined);

  return command(({ get, set }, ...signals: AbortSignal[]) => {
    get(controller$)?.abort();
    const controller = new AbortController();
    set(controller$, controller);

    return AbortSignal.any([controller.signal, ...signals]);
  });
}

export function onDomEventFn<T>(callback: (e: T) => void | Promise<void>) {
  return function (e: T) {
    detach(callback(e), Reason.DomCallback);
  };
}

export function onRef<T extends HTMLElement | SVGSVGElement>(
  command$: Command<void | Promise<void>, [T, AbortSignal]>,
) {
  return command(({ set }, el: T | null) => {
    if (!el) {
      return;
    }

    const ctrl = new AbortController();

    detach(set(command$, el, ctrl.signal), Reason.DomCallback, "onRef");

    return () => {
      ctrl.abort();
    };
  });
}

/**
 * Create a deferred promise that can be resolved/rejected externally.
 * The promise is automatically rejected when the abort signal is triggered.
 * Caller-owned rejections stay tracked for teardown but are reported only by
 * the operation consuming the receipt, after its domain-specific handling.
 */
export interface DeferredPromise<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (reason?: unknown) => void;
  settled: () => boolean;
}

export function createDeferredPromise<T>(
  ...args:
    | [signal: AbortSignal]
    | [options: { readonly rejection: "owner" }, signal: AbortSignal]
): DeferredPromise<T> {
  const signal = args.length === 1 ? args[0] : args[1];
  const { promise, resolve, reject } = Promise.withResolvers<T>();
  let settled = false;
  let removeAbortListener = () => {};

  const settleOnce = (settlePromise: () => void) => {
    if (settled) {
      throw new Error("Deferred promise already settled");
    }
    settled = true;
    removeAbortListener();
    settlePromise();
  };

  if (args.length === 1) {
    detach(promise, Reason.Deferred);
  } else {
    detach(Promise.allSettled([promise]), Reason.Deferred);
  }

  const guardedResolve = (value: T) => {
    settleOnce(() => {
      resolve(value);
    });
  };

  const guardedReject = (reason?: unknown) => {
    settleOnce(() => {
      reject(reason);
    });
  };

  const onAbort = () => {
    if (!settled) {
      guardedReject(signal.reason);
    }
  };

  if (signal.aborted) {
    guardedReject(signal.reason);
  } else {
    removeAbortListener = () => {
      signal.removeEventListener("abort", onAbort);
    };
    signal.addEventListener("abort", onAbort, { once: true });
  }

  return {
    promise,
    resolve: guardedResolve,
    reject: guardedReject,
    settled: () => {
      return settled;
    },
  };
}

// ---------------------------------------------------------------------------
// Shared asynchronous operation and command helpers
// ---------------------------------------------------------------------------

/** A computed can express demand, but cannot access the owner's signal,
 * run a command, or start I/O. Its promise adopts the command's result. */
interface Demand<Input, Result> {
  request(input: Input): Promise<Result>;
}

class ReadDemand<Input, Result> implements Demand<Input, Result> {
  ready = Promise.withResolvers<void>();
  readonly pending: {
    input: Input;
    result: PromiseWithResolvers<Result>;
  }[] = [];
  private closed?: { reason: unknown };

  request(input: Input): Promise<Result> {
    if (this.closed) {
      return Promise.reject(this.closed.reason);
    }
    const result = Promise.withResolvers<Result>();
    this.pending.push({ input, result });
    this.ready.resolve();
    return result.promise;
  }

  close(reason: unknown) {
    this.closed = { reason };
    for (const { result } of this.pending.splice(0)) {
      result.reject(reason);
    }
    this.ready.resolve();
  }
}

/** Bind an on-demand read to one setup, selection or mounted element. Wait
 * only for demand, never for a previous request: independent reads can overlap.
 * Memoization and invalidation remain with the consuming computed. */
export function createDemandReader<Input, Result>(
  load: (input: Input, signal: AbortSignal) => Promise<Result>,
) {
  // Convert synchronous throws to one failed read without stranding peers.
  async function run(input: Input, signal: AbortSignal) {
    signal.throwIfAborted();
    const value = await load(input, signal);
    signal.throwIfAborted();
    return value;
  }
  const serve$ = command(
    async (_, reads: ReadDemand<Input, Result>, signal: AbortSignal) => {
      signal.addEventListener(
        "abort",
        () => {
          reads.close(signal.reason);
        },
        { once: true },
      );
      while (!signal.aborted) {
        await reads.ready.promise;
        if (signal.aborted) {
          return;
        }
        reads.ready = Promise.withResolvers<void>();
        for (const { input, result } of reads.pending.splice(0)) {
          result.resolve(run(input, signal));
        }
      }
    },
  );
  return command(({ set }, signal: AbortSignal): Demand<Input, Result> => {
    signal.throwIfAborted();
    const reads = new ReadDemand<Input, Result>();
    detach(set(serve$, reads, signal), Reason.Daemon, "on-demand reads");
    return reads;
  });
}

export function waitForAnimationFrame(signal: AbortSignal): Promise<void> {
  signal.throwIfAborted();
  if (
    typeof window === "undefined" ||
    typeof globalThis.window.requestAnimationFrame !== "function" ||
    typeof globalThis.window.cancelAnimationFrame !== "function"
  ) {
    return Promise.resolve();
  }

  const deferred = createDeferredPromise<void>(signal);
  const frame = globalThis.window.requestAnimationFrame(() => {
    signal.removeEventListener("abort", cancel);
    if (!deferred.settled()) {
      deferred.resolve(undefined);
    }
  });
  function cancel(): void {
    globalThis.window.cancelAnimationFrame(frame);
  }
  signal.addEventListener("abort", cancel, { once: true });
  return deferred.promise;
}

export async function waitForBrowserPaint(signal: AbortSignal): Promise<void> {
  await waitForAnimationFrame(signal);
  await waitForAnimationFrame(signal);
}

/** Report local voice failures while preserving the operation's rejection. */
function commandSignal(
  args: readonly [...unknown[], AbortSignal],
): AbortSignal {
  // TypeScript cannot address the last element of a generic variadic tuple.
  return args[args.length - 1] as AbortSignal;
}

/**
 * Wait for a quiet interval before invoking the command with its latest args.
 * A new call cancels the previous delay and cooperatively cancels active work.
 * A bucket key limits cancellation to that key within the current Store.
 * Superseded calls reject with AbortError; the latest call returns its result.
 * The final argument is the caller's lifecycle signal, as on the source command.
 */
export function debounceCommand<T, Args extends unknown[]>(
  command$: Command<T, [...Args, AbortSignal]>,
  intervalMs: number,
  bucketKey?: NoInfer<(...args: Args) => CommandBucketKey>,
): Command<Promise<Awaited<T>>, [...Args, AbortSignal]> {
  const getBuckets$ = commandBucketMap<AbortController>();

  const runDebounced$ = command(
    async (
      { set },
      args: [...Args, AbortSignal],
      signal: AbortSignal,
    ): Promise<Awaited<T>> => {
      await delay(IN_VITEST ? 0 : intervalMs, { signal });
      const invocationArgs: [...Args, AbortSignal] = [...args];
      invocationArgs[invocationArgs.length - 1] = signal;
      const result = await set(command$, ...invocationArgs);
      signal.throwIfAborted();
      return result;
    },
  );

  const schedule$ = command(
    async (
      { set },
      args: [...Args, AbortSignal],
      parentSignal: AbortSignal,
    ): Promise<Awaited<T>> => {
      parentSignal.throwIfAborted();
      const buckets = set(getBuckets$);
      const key = bucketKey
        ? bucketKey(...commandBusinessArgs(args))
        : DEFAULT_COMMAND_BUCKET;
      const previous = buckets.get(key);
      const controller = new AbortController();
      buckets.set(key, controller);
      previous?.abort();
      const signal = AbortSignal.any([controller.signal, parentSignal]);
      return await set(runDebounced$, args, signal).finally(() => {
        if (buckets.get(key) === controller) {
          buckets.delete(key);
        }
      });
    },
  );

  return command(({ set }, ...args: [...Args, AbortSignal]) => {
    return set(schedule$, args, commandSignal(args));
  });
}

type CommandBucketKey = string | number | symbol;

const DEFAULT_COMMAND_BUCKET = Symbol("default");

interface ThrottleRun<T, Args extends unknown[]> {
  readonly promise: Promise<T>;
  args: [...Args, AbortSignal];
}

interface ThrottleBucket<T, Args extends unknown[]> {
  lastStartedAt: number | null;
  active: Promise<T> | null;
  trailing: ThrottleRun<T, Args> | null;
}

function commandBusinessArgs<Args extends unknown[]>(
  args: readonly [...Args, AbortSignal],
): Args {
  // TypeScript cannot slice a generic variadic tuple from the end.
  return args.slice(0, -1) as Args;
}

function isThrottleBucketExpired<T, Args extends unknown[]>(
  bucket: ThrottleBucket<T, Args>,
  intervalMs: number,
  currentTime: number,
): boolean {
  return (
    bucket.active === null &&
    bucket.trailing === null &&
    (intervalMs <= 0 ||
      bucket.lastStartedAt === null ||
      currentTime - bucket.lastStartedAt >= intervalMs)
  );
}

function getOrCreateThrottleBucket<T, Args extends unknown[]>(
  buckets: Map<CommandBucketKey, ThrottleBucket<T, Args>>,
  key: CommandBucketKey,
  intervalMs: number,
): ThrottleBucket<T, Args> {
  const existing = buckets.get(key);
  if (existing !== undefined) {
    return existing;
  }
  if (intervalMs > 0 && buckets.size > 0) {
    const currentTime = now();
    for (const [candidateKey, candidate] of buckets) {
      if (isThrottleBucketExpired(candidate, intervalMs, currentTime)) {
        buckets.delete(candidateKey);
      }
    }
  }
  const created: ThrottleBucket<T, Args> = {
    lastStartedAt: null,
    active: null,
    trailing: null,
  };
  buckets.set(key, created);
  return created;
}

function commandBucketMap<Bucket>() {
  const buckets$ = state<Map<CommandBucketKey, Bucket> | null>(null);

  return command(({ get, set }) => {
    const existing = get(buckets$);
    if (existing !== null) {
      return existing;
    }
    const created = new Map<CommandBucketKey, Bucket>();
    set(buckets$, created);
    return created;
  });
}

/**
 * Serialize command executions with a minimum interval between their starts.
 * An idle call starts immediately. Further calls share one trailing execution,
 * which uses the latest args without extending the interval. Every caller can
 * await its execution's result or error.
 *
 * Pass `bucketKey` to partition scheduling state by key. Calls within a bucket
 * share the execution owner's signal. Each Store has independent buckets.
 */
export function throttleCommand<T, Args extends unknown[]>(
  command$: Command<T, [...Args, AbortSignal]>,
  intervalMs: number,
  bucketKey?: NoInfer<(...args: Args) => CommandBucketKey>,
): Command<Promise<Awaited<T>>, [...Args, AbortSignal]> {
  const getBuckets$ = commandBucketMap<ThrottleBucket<Awaited<T>, Args>>();

  const executeScheduled$ = command(
    async (
      { set },
      bucket: ThrottleBucket<Awaited<T>, Args>,
      run: ThrottleRun<Awaited<T>, Args>,
      signal: AbortSignal,
    ): Promise<Awaited<T>> => {
      if (bucket.active) {
        await Promise.allSettled([bucket.active]);
        signal.throwIfAborted();
      }
      const { lastStartedAt } = bucket;
      const remaining =
        lastStartedAt === null
          ? 0
          : Math.max(0, lastStartedAt + intervalMs - now());
      if (remaining > 0) {
        await delay(IN_VITEST ? 0 : remaining, { signal });
      }
      signal.throwIfAborted();
      bucket.trailing = null;
      bucket.active = run.promise;
      bucket.lastStartedAt = now();
      const result = await set(command$, ...run.args);
      signal.throwIfAborted();
      return result;
    },
  );

  const schedule$ = command(
    async (
      { set },
      args: [...Args, AbortSignal],
      signal: AbortSignal,
    ): Promise<Awaited<T>> => {
      signal.throwIfAborted();
      const buckets = set(getBuckets$);
      const key = bucketKey
        ? bucketKey(...commandBusinessArgs(args))
        : DEFAULT_COMMAND_BUCKET;
      const bucket = getOrCreateThrottleBucket(buckets, key, intervalMs);
      if (bucket.trailing) {
        bucket.trailing.args = args;
        return bucket.trailing.promise;
      }

      // Publish the shared result before a synchronous command can re-enter.
      const { promise, resolve } = Promise.withResolvers<Awaited<T>>();
      const run = { args, promise };
      bucket.trailing = run;
      resolve(set(executeScheduled$, bucket, run, signal));
      return await promise.finally(() => {
        if (bucket.active === promise) {
          bucket.active = null;
        }
        if (bucket.trailing === run) {
          bucket.trailing = null;
        }
        if (isThrottleBucketExpired(bucket, intervalMs, now())) {
          buckets.delete(key);
        }
      });
    },
  );

  return command(({ set }, ...args: [...Args, AbortSignal]) => {
    return set(schedule$, args, commandSignal(args));
  });
}
