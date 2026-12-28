import { RuleTester } from "@typescript-eslint/rule-tester";
import { describe, it, afterAll } from "vitest";
import rule from "../rules/no-get-signal.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const ruleTester = new RuleTester();
const signals = "/project/turbo/apps/platform/src/signals";
const filename = `${signals}/feature/action.ts`;

ruleTester.run("no-get-signal", rule, {
  valid: [
    // Non-AbortSignal state — allowed
    {
      code: "const count$ = state(0); command(({ get }) => { get(count$); })",
    },
    // AbortSignal passed as parameter — allowed
    {
      code: "command(async ({ get }, signal: AbortSignal) => { signal.throwIfAborted(); })",
    },
    // store.get() call — should not be flagged (different pattern)
    {
      code: "const signal$ = state<AbortSignal>(new AbortController().signal); command(({ get }) => { store.get(signal$); })",
    },
    // Computed with non-AbortSignal type arg — allowed
    {
      code: "const count$ = computed<number>(() => 0); command(({ get }) => { get(count$); })",
    },
    // Unrelated imports remain outside the AST-only check.
    {
      code: "import { signal$ } from './other'; command(({ get }) => { get(signal$); })",
    },
    {
      filename,
      code: `import { pageSignal$ } from "../page-signal.ts";
        command(({ get }, pageSignal$) => get(pageSignal$));`,
    },
    {
      filename,
      code: `import * as lifetime from "@/signals/root-signal";
        function read(lifetime) { return get(lifetime.rootSignal$); }`,
    },
    {
      filename,
      code: `const rootSignal$ = state(0); get(rootSignal$);
        function run(pageSignal$) { return get(pageSignal$); }`,
    },
    {
      filename,
      code: `import { pageSignal$ } from "./page-signal.ts";
        import { rootSignal$ } from "../../other/signals/root-signal";
        get(pageSignal$); get(rootSignal$);`,
    },
    {
      filename,
      code: `import { pageSignal$ } from "other/signals/page-signal";
        import { rootVersion$ as rootSignal$ } from "../root-signal.ts";
        get(pageSignal$); get(rootSignal$);`,
    },
    {
      filename,
      code: `import type { pageSignal$ } from "../page-signal.ts";
        import { type rootSignal$ } from "../root-signal.ts";
        type Owner = typeof pageSignal$ | typeof rootSignal$;`,
    },
    {
      filename,
      code: `import * as root from "../root-signal.ts";
        get(root.rootVersion$); get(root[key]);`,
    },
    {
      filename,
      code: `import { pageSignal$ } from "../page-signal.ts";
        command(({ set }, signal: AbortSignal) => set(load$, signal));
        useGet(pageSignal$); store.get(pageSignal$); pass(pageSignal$);`,
    },
    {
      filename: "/project/turbo/apps/platform/src/views/card.tsx",
      code: `import { rootSignal$ } from "../signals/root-signal.ts";
        get(rootSignal$); useGet(rootSignal$);`,
    },
    {
      code: `const signal$ = state<AbortSignal>(controller.signal);
        function other(signal$) { return get(signal$); }`,
    },
    {
      filename,
      code: `import { pageSignal$ } from "../page-signal.ts";
        command(({ get: read }) => {
          function forward(read) { return read(pageSignal$); }
          return forward(callback);
        });`,
    },
    {
      filename,
      code: `function createLayoutRef(rootSignal: AbortSignal) {
        return onRef(command(({ set }, element: HTMLElement, signal: AbortSignal) => {
          signal.addEventListener("abort", () => set(refresh$, rootSignal), { once: true });
          set(measure$, element, signal);
        }));
      }`,
    },
    {
      filename,
      code: `import * as cc from "ccstate";
        import { pageSignal$ as owner } from "../page-signal.ts";
        function configure(cc) { return cc.computed(read => read(owner)); }
        cc.command(({ get: read }, owner) => read(owner));`,
    },
  ],
  invalid: [
    {
      filename,
      code: `import { command as run } from "ccstate";
        import * as cc from "ccstate";
        import * as page from "#signals/page-signal.ts";
        import { rootSignal$ as root } from "/src/signals/root-signal.js";
        run(({ get: read }) => read(page.pageSignal$));
        cc.computed(read => read(root));`,
      errors: [
        { messageId: "noGetSignal", line: 5 },
        { messageId: "noGetSignal", line: 6 },
      ],
    },
    {
      filename: `${signals}/page-signal.ts`,
      code: `import { rootSignal$ } from "./root-signal.ts";
        const innerPageSignal$ = state<AbortSignal | undefined>(undefined);
        export const pageSignal$ = computed((get) =>
          get(innerPageSignal$) ?? get(rootSignal$)
        );`,
      errors: [
        { messageId: "noGetSignal", line: 4, column: 11 },
        { messageId: "noGetSignal", line: 4, column: 36 },
      ],
    },
    {
      filename,
      code: `import { pageSignal$ as owner } from "../page-signal.ts";
        command(({ get: read }) => read(owner));
        computed(read => read(owner));`,
      errors: [
        { messageId: "noGetSignal", line: 2 },
        { messageId: "noGetSignal", line: 3 },
      ],
    },
    {
      filename,
      code: `import * as root from "@signals/root-signal.ts";
        const key = "rootSignal$"; get(root[key]);`,
      errors: [{ messageId: "noGetSignal" }],
    },
    {
      filename,
      code: `import { pageSignal$ } from "../page-signal.ts";
        command(({ get }, signal?: AbortSignal) => signal ?? get(pageSignal$));`,
      errors: [{ messageId: "noGetSignal", line: 2 }],
    },
    {
      filename: `${signals}/bootstrap.ts`,
      code: `import { rootSignal$ as owner } from "./root-signal";
        function shadow(owner) { return get(owner); }
        command(({ get }) => get(owner));`,
      errors: [{ messageId: "noGetSignal", line: 3 }],
    },
    {
      filename,
      code: `import { pageSignal$ as life } from "@/signals/page-signal";
        import * as root from "~/signals/root-signal.ts";
        get(life); get(root.rootSignal$); get(root["rootSignal$"]);`,
      errors: Array.from({ length: 3 }, () => ({
        messageId: "noGetSignal" as const,
      })),
    },
    {
      filename,
      code: `import * as page from "./sub/../../page-signal.js";
        get(page.pageSignal$!);`,
      errors: [{ messageId: "noGetSignal" }],
    },
    {
      filename,
      code: `import { rootSignal$ } from "../root-signal.ts";
        const layoutRef$ = onRef(
          command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
            signal.addEventListener("abort", () => set(refresh$, get(rootSignal$)));
          })
        );`,
      errors: [{ messageId: "noGetSignal", line: 4 }],
    },
    {
      filename,
      code: `command(({ get }) => get(pageSignal$));
        import { pageSignal$ } from "src/signals/page-signal.ts";`,
      errors: [{ messageId: "noGetSignal" }],
    },
    {
      code: `import { state as createState } from "ccstate";
        import * as cc from "ccstate";
        const first$ = createState<AbortSignal>(controller.signal);
        const second$ = cc.computed<AbortSignal>(() => controller.signal);
        cc.command(({ get: read }) => read(first$) ?? read(second$));`,
      errors: [
        { messageId: "noGetSignal", line: 5 },
        { messageId: "noGetSignal", line: 5 },
      ],
    },
    // state<AbortSignal>(...) detected via type argument
    {
      code: "const signal$ = state<AbortSignal>(new AbortController().signal); command(({ get }) => { get(signal$); })",
      errors: [{ messageId: "noGetSignal" }],
    },
    // state initialized with new AbortController() — detected via initializer
    {
      code: "const ctrl$ = state(new AbortController()); command(({ get }) => { get(ctrl$); })",
      errors: [{ messageId: "noGetSignal" }],
    },
    // state initialized with new AbortController().signal — member expression
    {
      code: "const sig$ = state(new AbortController().signal); command(({ get }) => { get(sig$); })",
      errors: [{ messageId: "noGetSignal" }],
    },
    // computed<AbortSignal>(...) — also flagged
    {
      code: "const signal$ = computed<AbortSignal>(() => new AbortController().signal); command(({ get }) => { get(signal$); })",
      errors: [{ messageId: "noGetSignal" }],
    },
    // AbortSignal | undefined union type
    {
      code: "const signal$ = state<AbortSignal | undefined>(undefined); command(({ get }) => { get(signal$); })",
      errors: [{ messageId: "noGetSignal" }],
    },
    // AbortSignal | null union type
    {
      code: "const signal$ = state<AbortSignal | null>(null); command(({ get }) => { get(signal$); })",
      errors: [{ messageId: "noGetSignal" }],
    },
  ],
});
