import { RuleTester } from "@typescript-eslint/rule-tester";
import { describe, it, afterAll } from "vitest";
import rule from "../rules/no-test-delay.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const ruleTester = new RuleTester();

ruleTester.run("no-test-delay", rule, {
  valid: [
    // Importing non-delay from msw is fine
    {
      code: `import { http, HttpResponse } from "msw";`,
    },
    // Importing non-delay from signal-timers is fine
    {
      code: `import { timeout } from "signal-timers";`,
    },
    // createDeferredPromise is the recommended pattern
    {
      code: `import { createDeferredPromise } from "../../signals/utils.ts";`,
    },
    // vi.waitFor is fine
    {
      code: `await vi.waitFor(() => { expect(x).toBe(1); });`,
    },
    // The application clock is controlled without replacing timer scheduling.
    { code: `mockNow(boundary, context.signal);` },
    { code: `mockNow(() => now, context.signal);` },
    { code: `mockMonotonicNow(() => { return current; }, context.signal);` },
    { code: `mockMonotonicNow(elapsed, context.signal);` },
    { code: `const start = Date.now(); mockNow(() => start, signal);` },
    {
      code: `function setup(performance) { mockNow(() => performance.now(), signal); }`,
    },
    {
      code: `mockNow(() => { const log = () => Date.now(); return current; }, signal);`,
    },
    // Reading a clock need not control the loop.
    {
      code: `while (queue.length && queue[0]!.expiresAt <= performance.now()) { queue.shift(); }`,
    },
    { code: `let n = 0; while (n < limit) { n = n + 1; }` },
    { code: `for (let i = 0; i < count; i++) { record(performance.now()); }` },
    {
      code: `while (jobs.length) { schedule(jobs.pop(), () => Date.now() >= deadline); }`,
    },
    {
      code: `while (items.length) { if (Date.now() >= items[0].expiresAt) break; items.shift(); }`,
    },
    {
      code: `for (let i = 0; i < items.length; i++) { if (Date.now() > items[i].expiresAt) continue; use(items[i]); }`,
    },
    {
      code: `const start = Date.now(); while (remaining > start) remaining--;`,
    },
    { code: `do { elapsed += 100; } while (elapsed < deadline);` },
    { code: `const elapsed = performance.now() - started; record(elapsed);` },
    { code: `expect(now() - started).toBe(3000);` },
    { code: `expect(Date.now()).toBe(boundary);` },
    { code: `import { setImmediate } from "node:timers/promises";` },
    {
      code: `const elapsed = Date.now() - started; function check() { const elapsed = 1; expect(elapsed).toBe(1); }`,
    },
    {
      code: `vi.useFakeTimers();`,
      filename:
        "/repo/apps/platform/src/lib/__tests__/visual-viewport-keyboard.test.ts",
      options: [
        {
          allowed: [
            {
              file: "src/lib/__tests__/visual-viewport-keyboard.test.ts",
              kinds: ["fakeTimer"],
              reason: "Migration tracked by issue 35594",
            },
          ],
        },
      ],
    },
  ],
  invalid: [
    // delay from signal-timers
    {
      code: `import { delay } from "signal-timers";`,
      errors: [{ messageId: "noDelayImport" }],
    },
    // delay from msw
    {
      code: `import { delay } from "msw";`,
      errors: [{ messageId: "noDelayImport" }],
    },
    // delay among other msw imports
    {
      code: `import { http, HttpResponse, delay } from "msw";`,
      errors: [{ messageId: "noDelayImport" }],
    },
    // setTimeout
    {
      code: `setTimeout(() => {}, 100);`,
      errors: [{ messageId: "noSetTimeout" }],
    },
    // setInterval
    {
      code: `setInterval(() => {}, 1000);`,
      errors: [{ messageId: "noSetInterval" }],
    },
    {
      code: `window.setTimeout(() => {}, 100);`,
      errors: [{ messageId: "noSetTimeout" }],
    },
    {
      code: `globalThis.setInterval(() => {}, 100);`,
      errors: [{ messageId: "noSetInterval" }],
    },
    {
      code: `import { setTimeout as delay } from "node:timers/promises";`,
      errors: [{ messageId: "noDelayImport" }],
    },
    {
      code: `import { setInterval as tick } from "node:timers";`,
      errors: [{ messageId: "noDelayImport" }],
    },
    {
      code: `import { delay as pause } from "signal-timers";`,
      errors: [{ messageId: "noDelayImport" }],
    },
    {
      code: `import { delay } from "msw";`,
      filename:
        "/repo/apps/platform/src/lib/__tests__/visual-viewport-keyboard.test.ts",
      options: [
        {
          allowed: [
            {
              file: "src/lib/__tests__/visual-viewport-keyboard.test.ts",
              kinds: ["fakeTimer"],
              reason: "Migration tracked by issue 35594",
            },
          ],
        },
      ],
      errors: [{ messageId: "noDelayImport" }],
    },
    ...[
      "useFakeTimers",
      "advanceTimersByTime",
      "advanceTimersByTimeAsync",
      "advanceTimersToNextTimer",
      "setSystemTime",
      "runAllTimers",
      "runOnlyPendingTimers",
      "runOnlyPendingTimersAsync",
    ].map((method) => ({
      code: `vi.${method}(3000);`,
      errors: [{ messageId: "noFakeTimer" as const }],
    })),
    {
      code: `expect(Date.now() - started).toBeGreaterThanOrEqual(3000);`,
      errors: [{ messageId: "noElapsedTime" }],
    },
    {
      code: `const elapsed = performance.now() - started; expect(elapsed).toBeLessThan(3000);`,
      errors: [{ messageId: "noElapsedTime" }],
    },
    ...[
      `while (performance.now() - start < 10) {}`,
      `for (; Date.now() < deadline;) {}`,
      `do {} while (monotonicNow() < deadline);`,
      `while (true) { if (Date.now() >= deadline) break; }`,
      `function wait() { for (;;) { if (monotonicNow() - start >= 10) return; } }`,
      `do { if (performance.now() < deadline) continue; break; } while (true);`,
      `for (;;) { performance.now(); }`,
      `while (true) { const t = performance.now(); const dt = t - start; if (dt > 10) break; }`,
      `while (!signal.aborted) { count++; if (performance.now() >= end) break; }`,
      `import * as time from "./time"; while (time.monotonicNow() < end) {}`,
      `while (true) { const sample = performance.now(); }`,
      `while (!done) { const elapsed = performance.now() - start; if (elapsed >= 20) break; }`,
      `let sample = 0; do { sample = Date.now(); } while (sample < deadline);`,
    ].map((code) => ({
      code,
      errors: [{ messageId: "noBusyWait" as const }],
    })),
    ...[
      `mockNow(() => Date.now(), context.signal);`,
      `mockNow(Date.now, signal);`,
      `import { mockMonotonicNow as setClock } from "./time"; setClock(() => performance.now() * 10, signal);`,
      `const sample = () => globalThis.Date.now(); time.mockNow(sample, signal);`,
      `function read() { const t = performance.now(); return t * 10; } mockMonotonicNow(read, signal);`,
      `mockMonotonicNow(() => performance.now(), context.signal);`,
      `mockNow(function () { return Date.now() * speed; }, context.signal);`,
      `mockMonotonicNow(() => { return performance.now() * 10; }, context.signal);`,
      `mockMonotonicNow(() => { return base + (performance.now() - start) * speed; }, context.signal);`,
    ].map((code) => ({
      code,
      errors: [{ messageId: "noRealClockMock" as const }],
    })),
  ],
});
