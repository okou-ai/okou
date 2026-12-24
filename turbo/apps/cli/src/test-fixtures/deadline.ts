import { expect } from "vitest";

/** Drive one command deadline from the request it should cancel. */
export function controlledDeadline(expectedMs: number) {
  let active: AbortController | undefined;
  const durations: number[] = [];
  let pending: Request | undefined;
  return {
    start(milliseconds: number) {
      durations.push(milliseconds);
      const timer = new AbortController();
      if (milliseconds === expectedMs) active = timer;
      return timer.signal;
    },
    expire(request: Request) {
      if (!active) throw new Error("Expected an active command deadline");
      pending = request;
      active.abort(new DOMException("Command timed out", "TimeoutError"));
    },
    expectCancelled(expectedDurations = [expectedMs]) {
      expect(durations).toStrictEqual(expectedDurations);
      expect(pending?.signal.aborted).toBe(true);
      expect(pending?.signal.reason).toBe(active?.signal.reason);
    },
  };
}
