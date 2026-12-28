import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import rule from "../rules/no-state-in-computed.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const tester = new RuleTester();

tester.run("no-state-in-computed", rule, {
  valid: [
    `import { computed, state } from "ccstate";
     const version$ = state(0);
     computed(get => get(version$));`,
    `import { computed, state } from "ccstate";
     computed(get => { const state = get(selector$); return state(); });`,
    `import { computed } from "ccstate";
     import { state } from "another-library";
     computed(() => state());`,
    `import { computed, state } from "ccstate";
     computed(get => get(a$) ? get(b$) : get(c$));`,
  ],
  invalid: [
    {
      code: `import { computed, state } from "ccstate";
        computed(get => {
          get(session$);
          const version$ = state(0);
          return { version$ };
        });`,
      errors: [{ messageId: "nestedState" }],
    },
    {
      code: `import { computed as derive, state as cell } from "ccstate";
        derive(() => cell<number>(0));`,
      errors: [{ messageId: "nestedState" }],
    },
    {
      code: `import * as cc from "ccstate";
        cc.computed(function (read) {
          if (read(active$)) { return cc["state"](true); }
        });`,
      errors: [{ messageId: "nestedState" }],
    },
  ],
});
