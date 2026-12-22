import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import {
  createDeferredPromise,
  isAbortError,
  Reason,
  resetSignal,
  setLoop,
  waitLoopUntil,
  type DeferredPromise,
} from "../utils.ts";
import { monotonicNow } from "../../lib/time.ts";
import { claimBrowserFailure, detachBrowser } from "./reporting.ts";
import { captureSentryLogError, sentryLogContext } from "../../lib/sentry.ts";
import type { BrowserConnection } from "./browser.ts";
import { CdpFault } from "./cdp/errors.ts";
import { diagnostic } from "./viewer/diagnostic.ts";
import type { ImageRecovery } from "./viewer/image-recovery.ts";
import type { ViewerError, ViewerSnapshot } from "./viewer/types.ts";

interface RecoveryFailure {
  readonly status: "exhausted" | "terminal";
  readonly error: ViewerError;
}

export type BrowserRecoveryResult =
  { readonly status: "restored" } | RecoveryFailure;

type RecoveryPhase =
  "acquisition" | "screencast-start" | "frame-receipt" | "accepted-image";

function recoveryPhase(error: ViewerError): RecoveryPhase {
  if (error.frame) {
    return error.frame.phase === "decoding" ||
      error.frame.phase === "frame-rejected" ||
      error.frame.phase === "decode-failed"
      ? "accepted-image"
      : "frame-receipt";
  }
  if (
    error.request?.method === "Page.startScreencast" ||
    error.request?.method === "Page.stopScreencast"
  ) {
    return "screencast-start";
  }
  return "acquisition";
}

function reportFailure(result: RecoveryFailure, phase: RecoveryPhase) {
  const { error } = result;
  captureSentryLogError("Browser", [
    "Browser viewer recovery stopped",
    new CdpFault(
      error.kind,
      error.message,
      error.request?.code,
      error.request,
      {
        connection: error.connection,
        window: error.window,
        frame: error.frame,
      },
    ),
    sentryLogContext({
      tags: { browser_event: "recovery-stopped" },
      contexts: {
        browser_viewer: {
          kind: error.kind,
          transient: error.transient,
          ...(error.connection?.role ? { role: error.connection.role } : {}),
        },
        browser_recovery: {
          outcome: result.status,
          phase,
        },
        ...(error.connection
          ? { browser_connection: { ...error.connection } }
          : {}),
        ...(error.bridge ? { browser_bridge: { ...error.bridge } } : {}),
        ...(error.http ? { browser_http: { ...error.http } } : {}),
        ...(error.window ? { browser_window: { ...error.window } } : {}),
        ...(error.frame ? { browser_frame: { ...error.frame } } : {}),
      },
    }),
  ]);
}

export interface RecoveryTarget {
  readonly owner: object;
  readonly binding: BrowserConnection;
  readonly targetId: string;
}

export interface RecoveryView {
  readonly paused: boolean;
  /** The current descriptor request has not been confirmed by the runtime. */
  readonly pending: boolean;
  readonly nodes: object | null;
  readonly binding: BrowserConnection | null;
  readonly retiredFailure: object | null;
  readonly acquisition: object;
  readonly targetId: string | null;
  readonly authorized: boolean;
  readonly connected: boolean;
  readonly usable: boolean;
  readonly snapshot: ViewerSnapshot;
  readonly image: ImageRecovery | null;
}

interface RecoveryPorts {
  readonly view$: Computed<RecoveryView>;
  readonly reset$: ReturnType<typeof resetSignal>;
  readonly notification$: State<(() => void) | null>;
  readonly notify$: Command<void, []>;
  readonly restoration$: State<RecoveryTarget | null>;
  /** Attempt completion is not current readiness or window-absence proof. */
  readonly reconnect$: Command<Promise<void>, [AbortSignal]>;
  readonly retryImage$: Command<Promise<void>, [AbortSignal]>;
}

type RecoveryMode = "connection" | "image";
interface Failure {
  readonly owner: object;
  readonly error: ViewerError;
  readonly mode: RecoveryMode | null;
}
type RecoveryScope = Pick<RecoveryView, "nodes" | "binding" | "acquisition">;
interface SpentRecovery extends RecoveryScope {
  readonly result: RecoveryFailure;
}
interface ReportedFailure extends RecoveryScope {
  readonly targetId: string | null;
  readonly kind: ViewerError["kind"];
  readonly phase: RecoveryPhase;
}
interface RecoveryOperation extends RecoveryScope {
  readonly lifetime: object;
  readonly initialError: ViewerError | null;
  readonly completion: DeferredPromise<BrowserRecoveryResult>;
}

function cancelled(): DOMException {
  return new DOMException("The browser recovery was cancelled.", "AbortError");
}

export function sameRecoveryBinding(
  left: BrowserConnection,
  right: BrowserConnection,
): boolean {
  return (
    left.instanceId === right.instanceId && left.windowId === right.windowId
  );
}

function compatibleBinding(
  left: BrowserConnection | null,
  right: BrowserConnection | null,
): boolean {
  // A failed descriptor read can temporarily clear the current connection.
  return !left || !right || sameRecoveryBinding(left, right);
}

function failure(view: RecoveryView): Failure | null {
  const image = view.image;
  if (
    !view.nodes ||
    (image &&
      image.phase !== "settling" &&
      image.phase !== "ready" &&
      image.phase !== "blocked")
  ) {
    return null;
  }
  const error = image?.error ?? view.snapshot.error;
  if (!error || view.usable) {
    return null;
  }
  return {
    owner: image?.owner ?? error,
    error,
    mode: !error.transient
      ? null
      : image
        ? image.phase !== "blocked" && view.authorized && view.connected
          ? "image"
          : null
        : "connection",
  };
}

type RecoveryProgress =
  | { readonly status: "ready" }
  | { readonly status: "pending" }
  | {
      readonly status: "failed";
      readonly error: ViewerError;
      readonly mode: RecoveryMode | null;
    };

function recoveryProgress(view: RecoveryView): RecoveryProgress {
  // An interrupted native attempt may still expose its original error until
  // the replacement descriptor has been confirmed.
  if (view.pending) {
    return { status: "pending" };
  }
  if (view.usable) {
    return { status: "ready" };
  }
  const current = failure(view);
  if (current) {
    return { status: "failed", error: current.error, mode: current.mode };
  }
  if (view.binding === null) {
    return {
      status: "failed",
      error: diagnostic(
        new CdpFault("scope", "The assigned browser window is unavailable."),
      ),
      mode: null,
    };
  }
  return { status: "pending" };
}

function manualRecoveryMode(
  mode: RecoveryMode,
  automatic: boolean,
  index: number,
): RecoveryMode | null {
  return !automatic && index === 0 ? mode : null;
}

function recoveryMode(
  progress: RecoveryProgress,
  manualMode: RecoveryMode | null,
): RecoveryMode | null {
  return manualMode ?? (progress.status === "failed" ? progress.mode : null);
}

function attemptError(
  result: PromiseSettledResult<void>,
  current: Extract<RecoveryProgress, { status: "failed" }>,
  pending: boolean,
): ViewerError {
  return result.status === "fulfilled" ||
    pending ||
    isAbortError(result.reason) ||
    current.mode === null
    ? current.error
    : diagnostic(result.reason);
}

function sameScope(scope: RecoveryScope, view: RecoveryView): boolean {
  return (
    scope.nodes === view.nodes &&
    scope.acquisition === view.acquisition &&
    compatibleBinding(scope.binding, view.binding)
  );
}

function createRecoveryState(ports: RecoveryPorts) {
  const lifetime$ = state<object | null>(null);
  const active$ = state<RecoveryOperation | null>(null);
  const spent$ = state<SpentRecovery | null>(null);
  const reported$ = state<ReportedFailure | null>(null);
  const wake$ = state<DeferredPromise<void> | null>(null);

  // A terminal event stops further retries even when the pending attempt
  // is still unwinding and the viewer has moved on to another error.
  const progress$ = computed((get): RecoveryProgress => {
    const stopped = get(spent$);
    return stopped
      ? { status: "failed", mode: null, error: stopped.result.error }
      : recoveryProgress(get(ports.view$));
  });
  const stop$ = command(({ get, set }, result: RecoveryFailure) => {
    const view = get(ports.view$);
    const scope = {
      nodes: view.nodes,
      binding: get(active$)?.binding ?? view.binding,
      acquisition: view.acquisition,
    };
    set(spent$, { ...scope, result });
    const previous = get(reported$);
    const { kind } = result.error;
    const phase = recoveryPhase(result.error);
    if (
      result.status === "terminal" &&
      previous &&
      sameScope(previous, view) &&
      previous.targetId === view.targetId &&
      previous.kind === kind &&
      previous.phase === phase
    ) {
      return;
    }
    set(reported$, { ...scope, targetId: view.targetId, kind, phase });
    reportFailure(result, phase);
  });
  const finish$ = command(({ get, set }, outcome: BrowserRecoveryResult) => {
    const active = get(active$);
    if (!active || active.completion.settled()) {
      return;
    }
    const stopped = get(spent$);
    active.completion.resolve(stopped?.result ?? outcome);
    if (!stopped && outcome.status !== "restored") {
      set(stop$, outcome);
    }
  });
  return {
    lifetime$,
    active$,
    spent$,
    reported$,
    progress$,
    wake$,
    stop$,
    finish$,
  };
}
type RecoveryState = ReturnType<typeof createRecoveryState>;

function waitForRetry(interval: number, signal: AbortSignal): Promise<void> {
  const startAfter = monotonicNow() + interval;
  return waitLoopUntil(
    () => {
      return monotonicNow() >= startAfter;
    },
    1000,
    signal,
    { testIntervalMs: 0 },
  );
}

function createRecoveryAssertion(ports: RecoveryPorts, graph: RecoveryState) {
  return command(
    ({ get }, operation: RecoveryOperation, signal: AbortSignal) => {
      signal.throwIfAborted();
      const view = get(ports.view$);
      if (
        get(graph.active$) !== operation ||
        get(graph.lifetime$) !== operation.lifetime ||
        view.paused ||
        !sameScope(operation, view)
      ) {
        throw cancelled();
      }
    },
  );
}

function createRecoveryProgressWait(graph: RecoveryState) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const notification = createDeferredPromise<void>(
      { rejection: "owner" },
      signal,
    );
    set(graph.wake$, notification);
    using _notification = {
      [Symbol.dispose]: () => {
        if (get(graph.wake$) === notification) {
          set(graph.wake$, null);
        }
      },
    };
    // Registration precedes the read; the caller rechecks after every wake.
    if (get(graph.progress$).status !== "pending") {
      notification.resolve();
    }
    await notification.promise;
    signal.throwIfAborted();
  });
}

function createRecoveryRelease(ports: RecoveryPorts, graph: RecoveryState) {
  return command(({ get, set }, operation: RecoveryOperation) => {
    if (!operation.completion.settled()) {
      operation.completion.reject(cancelled());
    }
    if (get(graph.active$) !== operation) {
      return;
    }
    set(graph.active$, null);
    if (get(ports.restoration$)?.owner === operation) {
      set(ports.restoration$, null);
    }
    set(ports.notify$);
  });
}

function createRecoveryExecution(ports: RecoveryPorts, graph: RecoveryState) {
  const assertCurrent$ = createRecoveryAssertion(ports, graph);
  const waitForProgress$ = createRecoveryProgressWait(graph);
  const release$ = createRecoveryRelease(ports, graph);
  return command(
    async (
      { get, set },
      operation: RecoveryOperation,
      initialMode: RecoveryMode,
      automatic: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      const { completion } = operation;
      let lastError =
        operation.initialError ??
        diagnostic(
          new CdpFault("connection", "The browser could not recover."),
        );
      using _operation = {
        [Symbol.dispose]: () => {
          set(release$, operation);
        },
      };
      const deadline = monotonicNow() + 180_000;
      setLoop(
        () => {
          if (completion.settled()) {
            return true;
          }
          if (monotonicNow() < deadline) {
            return false;
          }
          set(graph.finish$, { status: "exhausted", error: lastError });
          set(ports.reset$);
          return true;
        },
        1000,
        signal,
        { testIntervalMs: 0 },
      );
      for (const [index, interval] of [1000, 2000, 4000].entries()) {
        set(assertCurrent$, operation, signal);
        if (automatic || index > 0) {
          await waitForRetry(interval, signal);
        }
        set(assertCurrent$, operation, signal);
        const manualMode = manualRecoveryMode(initialMode, automatic, index);
        let progress = get(graph.progress$);
        while (progress.status === "pending" && manualMode === null) {
          await set(waitForProgress$, signal);
          set(assertCurrent$, operation, signal);
          progress = get(graph.progress$);
        }
        if (progress.status === "ready") {
          set(graph.finish$, { status: "restored" });
          return;
        }
        if (progress.status === "failed") {
          lastError = progress.error;
        }
        const mode = recoveryMode(progress, manualMode);
        if (!mode) {
          set(graph.finish$, { status: "terminal", error: lastError });
          return;
        }
        const [result] = await Promise.allSettled([
          set(mode === "image" ? ports.retryImage$ : ports.reconnect$, signal),
        ]);
        signal.throwIfAborted();
        set(assertCurrent$, operation, signal);
        let afterAttempt = get(graph.progress$);
        const pendingAfterAttempt = afterAttempt.status === "pending";
        // Success or cancellation ends one native attempt, not a still-current
        // logical episode whose compatible resources are becoming ready.
        while (afterAttempt.status === "pending") {
          await set(waitForProgress$, signal);
          set(assertCurrent$, operation, signal);
          afterAttempt = get(graph.progress$);
        }
        if (afterAttempt.status === "ready") {
          set(graph.finish$, { status: "restored" });
          return;
        }
        lastError = attemptError(result, afterAttempt, pendingAfterAttempt);
        if (!lastError.transient || afterAttempt.mode === null) {
          set(graph.finish$, { status: "terminal", error: lastError });
          return;
        }
      }
      set(graph.finish$, { status: "exhausted", error: lastError });
    },
  );
}

function createRecoveryStart(
  ports: RecoveryPorts,
  graph: RecoveryState,
  execute$: ReturnType<typeof createRecoveryExecution>,
) {
  return command(
    (
      { get, set },
      mode: RecoveryMode,
      automatic: boolean,
      signal: AbortSignal,
    ): RecoveryOperation => {
      signal.throwIfAborted();
      const active = get(graph.active$);
      if (active) {
        return active;
      }
      const view = get(ports.view$);
      const lifetime = get(graph.lifetime$);
      if (!lifetime || !view.nodes || view.paused) {
        throw cancelled();
      }
      const scope = set(ports.reset$, signal);
      const operation: RecoveryOperation = {
        lifetime,
        initialError: failure(view)?.error ?? null,
        acquisition: view.acquisition,
        nodes: view.nodes,
        binding: view.binding,
        completion: createDeferredPromise<BrowserRecoveryResult>(
          { rejection: "owner" },
          scope,
        ),
      };
      set(graph.active$, operation);
      set(graph.spent$, null);
      // An automatic reconnect can rediscover the same failed tab on resume.
      if (!automatic) {
        set(graph.reported$, null);
      }
      if (view.binding && view.targetId) {
        set(ports.restoration$, {
          owner: operation,
          binding: view.binding,
          targetId: view.targetId,
        });
      }
      // The operation owns its result; native receipt cleanup may outlive cancellation.
      detachBrowser(
        set(execute$, operation, mode, automatic, scope),
        Reason.Daemon,
        "browser resource recovery",
      );
      return operation;
    },
  );
}

function createManualRecovery(
  graph: RecoveryState,
  start$: ReturnType<typeof createRecoveryStart>,
) {
  const join$ = command(
    async (_, operation: RecoveryOperation, signal: AbortSignal) => {
      signal.throwIfAborted();
      const result = await operation.completion.promise;
      signal.throwIfAborted();
      if (result.status !== "restored") {
        const fault = new CdpFault(result.error.kind, result.error.message);
        claimBrowserFailure(fault);
        throw fault;
      }
    },
  );
  const manual$ = command(
    async ({ get, set }, mode: RecoveryMode, signal: AbortSignal) => {
      signal.throwIfAborted();
      const active = get(graph.active$);
      if (active) {
        await set(join$, active, signal);
        return;
      }
      const operation = set(start$, mode, false, signal);
      await set(join$, operation, signal);
    },
  );
  return {
    reconnect$: command(({ set }, signal: AbortSignal) => {
      return set(manual$, "connection", signal);
    }),
    retryImage$: command(({ set }, signal: AbortSignal) => {
      return set(manual$, "image", signal);
    }),
  };
}

function createRecoveryObservation(
  ports: RecoveryPorts,
  graph: RecoveryState,
  start$: ReturnType<typeof createRecoveryStart>,
) {
  return command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const view = get(ports.view$);
    const active = get(graph.active$);
    if (view.paused) {
      // A foreground return may retry, but retains the last report.
      set(graph.spent$, null);
      return;
    }
    if (active && !sameScope(active, view)) {
      set(ports.reset$);
      return;
    }
    if (view.usable) {
      set(graph.spent$, null);
      set(graph.reported$, null);
      return;
    }
    const current = failure(view);
    if (
      !current ||
      current.owner === view.retiredFailure ||
      current.error === active?.initialError
    ) {
      return;
    }
    // A session can confirm a terminal failure during revalidation. Transient
    // errors must wait for the current descriptor and attempt to settle.
    if ((view.pending || active) && current.error.transient) {
      return;
    }
    if (!current.mode) {
      // Record terminal evidence before a tab action can cancel a pending retry.
      set(graph.stop$, { status: "terminal", error: current.error });
      return;
    }
    const spent = get(graph.spent$);
    if (spent && sameScope(spent, view)) {
      return;
    }
    set(start$, current.mode, true, signal);
  });
}

function createRecoveryWatch(
  ports: RecoveryPorts,
  graph: RecoveryState,
  start$: ReturnType<typeof createRecoveryStart>,
) {
  const observe$ = createRecoveryObservation(ports, graph, start$);
  return command(async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const lifetime = {};
    set(graph.lifetime$, lifetime);
    signal.addEventListener(
      "abort",
      () => {
        if (get(graph.lifetime$) === lifetime) {
          set(graph.lifetime$, null);
          set(ports.reset$);
          set(ports.restoration$, null);
        }
      },
      { once: true },
    );
    while (!signal.aborted) {
      const notification = createDeferredPromise<void>(
        { rejection: "owner" },
        signal,
      );
      const changed = () => {
        if (signal.aborted) {
          return;
        }
        // Publish the operation in the failure's own event, before React can
        // show a final error. The existing watch still owns cancellation.
        set(observe$, signal);
        const progress = get(graph.wake$);
        if (progress && !progress.settled()) {
          progress.resolve();
        }
        if (!notification.settled()) {
          notification.resolve();
        }
      };
      set(ports.notification$, () => {
        return changed;
      });
      using _notification = {
        [Symbol.dispose]: () => {
          if (get(ports.notification$) === changed) {
            set(ports.notification$, null);
          }
        },
      };
      set(observe$, signal);
      await notification.promise;
      signal.throwIfAborted();
    }
  });
}

/** One mounted owner serializes resource recovery; UI reads its actual operation. */
export function createViewerRecovery(ports: RecoveryPorts) {
  const graph = createRecoveryState(ports);
  const execute$ = createRecoveryExecution(ports, graph);
  const start$ = createRecoveryStart(ports, graph, execute$);
  return {
    ...createManualRecovery(graph, start$),
    watch$: createRecoveryWatch(ports, graph, start$),
    operation$: computed((get) => {
      return get(graph.active$)?.completion.promise ?? null;
    }),
  };
}
