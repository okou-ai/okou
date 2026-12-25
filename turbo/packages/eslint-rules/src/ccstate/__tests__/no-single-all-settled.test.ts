import path from "node:path";
import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import rule from "../rules/no-single-all-settled.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const tester = new RuleTester();

function invalid(code: string) {
  return { code, errors: [{ messageId: "singleOperation" as const }] };
}

tester.run("no-single-all-settled", rule, {
  valid: [
    "await save(signal); signal.throwIfAborted(); closeDialog();",
    "Promise.allSettled([]);",
    "Promise.allSettled(...args);",
    "Promise.allSettled([save(), ...(preview ? [upload()] : [])]);",
    "Promise.allSettled([a(), b()] as const);",
    "Promise.allSettled([...jobs]);",
    "Promise.allSettled([a, ...more]);",
    "Promise.allSettled([...[], ...[a, b]]);",
    "Promise.allSettled(flag ? [one()] : [first(), second()]);",
    "Promise.allSettled(flag ? jobs : [one()]);",
    "Promise.allSettled(jobs.map(start));",
    "const jobs = [one()]; jobs.push(two()); Promise.allSettled(jobs);",
    "const collect = Promise.allSettled.bind(Promise); collect([a, b]);",
    "const { allSettled: collect } = Promise; collect.call(Promise, [...jobs]);",
    "Promise.allSettled.apply(Promise, [[a, b]]);",
    "Promise.all([one()]);",
    "library.Promise.allSettled([one()]);",
    "function run(Promise) { return Promise.allSettled([one()]); }",
    "const window = fake; window.Promise.allSettled([one()]);",
    "import { Promise } from 'other'; Promise.allSettled([one()]);",
    "const P = Promise; function run(P) { return P.allSettled([one()]); }",
    "let P = Promise; P = other; P.allSettled([one()]);",
    "const P = Q, Q = P; P.allSettled([one()]);",
    "const key = chooseKey(); Promise[key]([one()]);",
    "const allSettled = other; allSettled([one()]);",
  ],
  invalid: [
    invalid("const [outcome] = await Promise.allSettled([save(),]);"),
    invalid("Promise.allSettled([operation]);"),
    invalid("await Promise.allSettled([release()]);"),
    invalid(
      'await Promise.allSettled([Promise.reject(new DOMException("cancelled", "AbortError"))]);',
    ),
    invalid(
      "const key = 'allSettled' as const; globalThis.window.Promise?.[key]?.([operation]);",
    ),
    invalid("Promise.allSettled.bind(Promise, [operation])();"),
    invalid("(0, Promise.allSettled).call(Promise, [operation]);"),
    invalid("returnValue(Promise.allSettled([operation] as const));"),
    invalid("Promise.allSettled(([operation]! satisfies Promise<void>[]));"),
    invalid("Promise.allSettled(<Promise<void>[]>[operation]);"),
    invalid("((Promise as PromiseConstructor).allSettled!)([operation]);"),
    invalid("(Promise.allSettled<Promise<void>[]>)([operation]);"),
    invalid("Promise?.['allSettled']?.([operation]);"),
    invalid("(self.Promise?.allSettled)?.([operation]);"),
    invalid("globalThis['Promise'][`allSettled`]([operation]);"),
    invalid("window.Promise.allSettled([operation]);"),
    invalid("global.Promise.allSettled([operation]);"),
    invalid("const key = 'all' + 'Settled'; Promise[key]([operation]);"),
    invalid("const P = Promise; const Q = P; Q.allSettled([operation]);"),
    invalid(
      "const host = globalThis; const {Promise: P} = host; P.allSettled([operation]);",
    ),
    invalid(
      "const {Promise: {allSettled: collect}} = window; collect.call(Promise, [operation]);",
    ),
    invalid("const {allSettled} = Promise; allSettled([operation]);"),
    invalid(
      "const collect = Promise.allSettled.bind(Promise); collect([operation]);",
    ),
    invalid(
      "const collect = Promise['allSettled']; collect.apply(Promise, [[operation]]);",
    ),
    invalid("let collect; collect = Promise.allSettled; collect([operation]);"),
    invalid("Promise.allSettled(flag ? [operation] : []);"),
    invalid("Promise.allSettled(flag ? [a()] : [b()] as const);"),
    invalid("Promise.allSettled([...(flag ? [] : [operation])]);"),
    invalid("Promise.allSettled([operation, ...[]]);"),
    invalid("Promise.allSettled(...[[operation]] as const);"),
    invalid("const jobs = [operation] as const; Promise.allSettled(jobs);"),
    invalid("Promise.allSettled([Promise.allSettled([a, b])]);"),
  ],
});

// Two independent, single-use allowances share one transport file.
const filename = path.resolve(
  import.meta.dirname,
  "../../../../../apps/platform/src/lib/desktop/clipboard.ts",
);
const connect = "Promise.allSettled([session]);";
const copy = "Promise.allSettled([writeLocal(kind, data)]);";
tester.run("no-single-all-settled inventory", rule, {
  valid: [
    { filename, code: connect },
    { filename, code: `${connect}\n${copy}` },
  ],
  invalid: [
    {
      filename: filename.replace("clipboard.ts", "other.ts"),
      ...invalid(connect),
    },
    { filename, ...invalid("Promise.allSettled([anotherSession]);") },
    { filename, ...invalid("Promise.allSettled([ session ]);") },
    {
      filename,
      code: `${connect}\n${copy}\n${connect}`,
      errors: [{ messageId: "singleOperation", line: 3 }],
    },
    {
      filename,
      code: `${copy}\n${copy}`,
      errors: [{ messageId: "singleOperation", line: 2 }],
    },
  ],
});
