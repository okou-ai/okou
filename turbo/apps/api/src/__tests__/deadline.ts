import { expect, onTestFinished } from "vitest";
import { now, withNowScopeForTest } from "../lib/time";

/** Expire the active provider operation without affecting later cleanup or retries. */
export function requestDeadline(expectedMs: number) {
  const timeout = new DOMException("Provider timed out", "TimeoutError");
  let active: { milliseconds: number; controller: AbortController } | undefined;
  let expiredMs: number | undefined;
  onTestFinished(() => {
    expect(expiredMs).toBe(expectedMs);
  });
  return {
    timeout,
    expire() {
      if (!active) {
        throw new Error("Expected an active provider deadline");
      }
      expiredMs = active.milliseconds;
      active.controller.abort(timeout);
    },
    run<T>(request: () => Promise<T>): Promise<T> {
      return withNowScopeForTest(request, {
        value: now(),
        startDeadline(milliseconds) {
          if (expiredMs !== undefined) {
            return AbortSignal.timeout(milliseconds);
          }
          active = { milliseconds, controller: new AbortController() };
          return active.controller.signal;
        },
      });
    },
  };
}
