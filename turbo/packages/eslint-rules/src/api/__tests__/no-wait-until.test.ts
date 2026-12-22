import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";

import { noWaitUntil } from "../rules/no-wait-until.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const tester = new RuleTester();

tester.run("no-wait-until", noWaitUntil, {
  valid: [
    "const waitUntil = Date.now(); const retry = { waitUntil, until: waitUntil };",
    "const { waitUntil: deadline } = record; if (deadline < now) retry();",
    'const deadline = record.waitUntil; const text = "ctx.waitUntil(work)";',
    "interface Runtime { waitUntil(work: Promise<void>): void }",
    'import type { waitUntil as Wait } from "./runtime";',
    "export function waitUntil(work: Promise<void>) { track(work); }",
    { filename: "/api/src/__tests__/example.ts", code: "vi.waitUntil(ready);" },
    {
      filename: "/api/src/example.test.ts",
      code: "await vi.waitUntil(ready);",
    },
    {
      filename: "/api/src/example.d.ts",
      code: "declare function waitUntil(): void;",
    },
  ],
  invalid: [
    'waitUntil("publish", publish());',
    'import { waitUntil } from "./context"; waitUntil(name, task);',
    "function schedule(task) { ctx.waitUntil(task); }",
    "currentRequestRuntime()?.waitUntil(work);",
    "request.executionCtx.waitUntil?.(work);",
    'ctx["wait" + "Until"](work);',
    'const key = "waitUntil"; runtime[key](work);',
    "(context.waitUntil!)(work);",
    "(waitUntil as Handler)(work);",
    "waitUntil.call(null, name, task);",
    "ctx.waitUntil.apply(ctx, [task]);",
    "const later = ctx.waitUntil.bind(ctx); later(task);",
    "const later = waitUntil; const run = later; run(name, task);",
    "const later = handle.waitUntil; later(work);",
    "const { waitUntil: defer } = context; defer(task);",
    'const { ["waitUntil"]: later = fallback } = context; later(task);',
    'import { waitUntil as defer } from "./context"; defer(name, task);',
    'import { waitUntil } from "./context"; wrap(waitUntil);',
    'export { waitUntil as schedule } from "./runtime";',
    "function leak() { return context.waitUntil; }",
    "function leak() { return currentRequestRuntime()?.waitUntil; }",
    "export const { waitUntil: schedule } = request.executionCtx;",
  ].map((code) => {
    return {
      filename: "/api/src/entry.ts",
      code,
      errors: [{ messageId: "newCall" as const }],
    };
  }),
});
