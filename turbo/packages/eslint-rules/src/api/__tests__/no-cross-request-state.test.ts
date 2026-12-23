import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";

import { noCrossRequestState } from "../rules/no-cross-request-state.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const ruleTester = new RuleTester();

ruleTester.run("no-cross-request-state", noCrossRequestState, {
  valid: [
    {
      code: `const client = singleton(() => { return new Client(); });`,
      options: [{ allowed: ["client"] }],
    },
    {
      code: `const { get: getMock, set: setMock } = testOverride(() => { return undefined; });`,
      options: [{ allowed: ["getMock"] }],
    },
    {
      code: `const rows = computed(async (get) => { return await get(db$); });`,
    },
  ],
  invalid: [
    {
      code: `const entries = singleton(() => { return new Map(); });`,
      options: [{ allowed: ["client"] }],
      errors: [{ messageId: "crossRequestState" }],
    },
    {
      code: `const tokens = envSingleton(() => { return { value: null }; });`,
      errors: [{ messageId: "crossRequestState" }],
    },
    {
      code: `export const manifest = testOverride<Entry>(() => { return {}; });`,
      errors: [{ messageId: "crossRequestState" }],
    },
  ],
});
