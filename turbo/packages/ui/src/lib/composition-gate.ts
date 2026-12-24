type CompositionPhase = "idle" | "composing" | "settling";

// Bound how long submission waits if a browser drops compositionend after blur
// or keyboard dismissal, while still letting a normal IME commit settle first.
const COMPOSITION_SETTLE_TIMEOUT_MS = 250;

interface CompositionWaiter {
  readonly resolve: () => void;
  readonly reject: (reason: unknown) => void;
}

export interface CompositionGate {
  readonly isComposing: () => boolean;
  readonly compositionStart: () => void;
  readonly compositionEnd: () => void;
  readonly notifySettled: () => void;
  readonly runWhenSettled: <T>(
    action: () => T,
    signal: AbortSignal,
  ) => Promise<T>;
  readonly cancel: (reason: unknown) => void;
}

export function createCompositionGate(): CompositionGate {
  let phase: CompositionPhase = "idle";
  let settleFrame: number | null = null;
  let commitTimeout: ReturnType<typeof setTimeout> | null = null;
  const waiters = new Set<CompositionWaiter>();

  const cancelSettleFrame = () => {
    if (settleFrame === null) {
      return;
    }
    cancelAnimationFrame(settleFrame);
    settleFrame = null;
  };

  const cancelCommitTimeout = () => {
    if (commitTimeout === null) {
      return;
    }
    clearTimeout(commitTimeout);
    commitTimeout = null;
  };

  const resolvePendingWaiters = () => {
    const pendingWaiters = [...waiters];
    waiters.clear();
    for (const waiter of pendingWaiters) {
      waiter.resolve();
    }
  };

  const flush = () => {
    if (phase === "composing") {
      return;
    }
    cancelSettleFrame();
    cancelCommitTimeout();
    phase = "idle";
    resolvePendingWaiters();
  };

  const flushTimedOutComposition = () => {
    commitTimeout = null;
    if (phase !== "composing") {
      return;
    }
    phase = "idle";
    resolvePendingWaiters();
  };

  const scheduleCommitTimeout = () => {
    if (commitTimeout !== null || phase !== "composing") {
      return;
    }
    commitTimeout = setTimeout(
      flushTimedOutComposition,
      COMPOSITION_SETTLE_TIMEOUT_MS,
    );
  };

  const isComposing = () => {
    return phase === "composing";
  };

  const compositionStart = () => {
    cancelSettleFrame();
    cancelCommitTimeout();
    phase = "composing";
  };

  const compositionEnd = () => {
    if (phase === "idle") {
      return;
    }
    cancelCommitTimeout();
    phase = "settling";
    cancelSettleFrame();
    settleFrame = requestAnimationFrame(flush);
  };

  const notifySettled = () => {
    if (phase === "settling") {
      flush();
    }
  };

  const waitUntilSettled = (signal: AbortSignal): Promise<void> => {
    return new Promise<void>((resolve, reject) => {
      const onAbort = () => {
        waiter.reject(signal.reason);
      };
      const cleanup = () => {
        waiters.delete(waiter);
        signal.removeEventListener("abort", onAbort);
        if (waiters.size === 0) {
          cancelCommitTimeout();
        }
      };
      const waiter: CompositionWaiter = {
        resolve: () => {
          cleanup();
          resolve();
        },
        reject: (reason) => {
          cleanup();
          reject(reason);
        },
      };
      waiters.add(waiter);
      signal.addEventListener("abort", onAbort, { once: true });
      if (phase === "composing") {
        scheduleCommitTimeout();
      }
    });
  };

  const runWhenSettled = async <T>(
    action: () => T,
    signal: AbortSignal,
  ): Promise<T> => {
    signal.throwIfAborted();
    if (phase !== "idle") {
      await waitUntilSettled(signal);
      signal.throwIfAborted();
    }
    return action();
  };

  const cancel = (reason: unknown) => {
    cancelSettleFrame();
    cancelCommitTimeout();
    phase = "idle";
    const pendingWaiters = [...waiters];
    waiters.clear();
    for (const waiter of pendingWaiters) {
      waiter.reject(reason);
    }
  };

  return {
    isComposing,
    compositionStart,
    compositionEnd,
    notifySettled,
    runWhenSettled,
    cancel,
  };
}
