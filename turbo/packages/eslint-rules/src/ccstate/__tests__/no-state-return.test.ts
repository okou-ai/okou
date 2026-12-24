import { RuleTester } from "@typescript-eslint/rule-tester";
import { computed, createStore } from "ccstate";
import { afterAll, describe, expect, it } from "vitest";
import { session } from "./state-return-fixture.ts";
import rule from "../rules/no-state-return.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

it("a consumer can write through the imported handle without replacing the computed result", () => {
  const store = createStore();
  const selected$ = computed(() => session.draft$);
  const handle = store.get(selected$);
  store.set(handle, "edited");
  expect(store.get(selected$)).toBe(handle);
  expect(store.get(session.draft$)).toBe("edited");
});

const tester = new RuleTester({
  languageOptions: {
    parserOptions: {
      tsconfigRootDir: import.meta.dirname,
      projectService: { allowDefaultProject: ["case.ts"] },
    },
  },
});
const prefix = `
  import { state as cell, computed, command, type State as Writable } from "ccstate";
  import * as cc from "ccstate";
  const value = cell(0);
`;
function sample(code: string) {
  return { filename: "case.ts", code: prefix + code };
}
function invalid(code: string, ...paths: string[]) {
  return {
    ...sample(code),
    errors: paths.map((path) => ({
      messageId: "exposed" as const,
      data: { path },
    })),
  };
}

const legacy =
  "// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return";
tester.run("no-state-return", rule, {
  valid: [
    sample(`${legacy}\nconst selected = computed(() => value)`),
    sample(`${legacy}.item\nfunction load() { return {item:value} }`),
    sample("function read(x: Writable<number>) { return x.init; }"),
    sample(
      "type State<T> = { init: T }; const local = (): State<number> => ({init: 0})",
    ),
    sample(
      "const result = () => ({read: computed(get=>get(value)), write: command(({set}, n: number)=>set(value,n))});",
    ),
    sample("const result = () => (x: Writable<number>) => x.init;"),
    sample(
      "function privateState() { const x=cell(0); return computed(get=>get(x)); }",
    ),
    sample(
      "interface Tree { next?: Tree; n: number } function tree(v: Tree){return v}",
    ),
    sample(
      "type Input = { consume(x: Writable<number>): void }; const pass=(x: Input) => x;",
    ),
    sample(
      "const result = () => command(({set}, target: Writable<number>)=>set(target, 0))",
    ),
  ],
  invalid: [
    invalid(
      `${legacy}\nconst old = () => value, added = () => value;`,
      "return",
    ),
    invalid(
      `${legacy.replace("2026-12-24", "2026-12-25")}\nconst f = () => value`,
      "return",
    ),
    {
      ...sample(`${legacy}\nfunction fixed(){return 1}`),
      errors: [{ messageId: "stale" }],
    },
    {
      ...sample(`${legacy}\nconst other = () => ({value})`),
      errors: [{ messageId: "stale" }, { messageId: "exposed" }],
    },
    {
      ...sample(`${legacy}\n\nconst other = () => value`),
      errors: [{ messageId: "stale" }, { messageId: "exposed" }],
    },
    invalid("const a = () => cell(1)", "return"),
    invalid(
      'import { session } from "./state-return-fixture.ts"; const selected = computed(() => session.draft$)',
      "return",
    ),
    invalid(
      'import { session } from "./state-return-fixture.ts"; const load = () => Promise.resolve(session)',
      "return<Promise>.draft$",
    ),
    invalid(
      'const f = (x: Pick<{item: Writable<number>}, "item">) => x',
      "return.item",
    ),
    invalid("const f = (x: Readonly<{v: Writable<number>}>) => x", "return.v"),
    invalid(
      "const f = (x: Record<'item', Writable<number>>) => x",
      "return.item",
    ),
    invalid(
      "const f = () => ({a:{b:{c:{d:{e:{f:{g:{value}}}}}}}})",
      "return.a.b.c.d.e.f.g.value",
    ),
    invalid(
      "const f = () => ({ read: async () => ({value}) })",
      "return.read()<Promise>.value",
      "return<Promise>.value",
    ),
    invalid("const f = function(){ return cc.state(1); }", "return"),
    invalid("class A { get val(){return value;} }", "return"),
    invalid(
      "const f = () => Promise.resolve({nested:Promise.resolve(value)})",
      "return<Promise>.nested<Promise>",
    ),
    invalid(
      "const f = () => ({x:1, value} as {x:number} & {value:Writable<number>})",
      "return.value",
    ),
    invalid("const a = computed(get=>{get(value);return cell({})})", "return"),
    invalid("const a = computed(() => ({ x: value }).x)", "return"),
    invalid("async function task(){ return value }", "return<Promise>"),
    invalid(
      "type Alias = Promise<Writable<number>>; function f(v:Alias): Alias {return v}",
      "return<Promise>",
    ),
    invalid(
      "class Test { current(){ return {cache: {pending: Promise.resolve(value)}} } }",
      "return.cache.pending<Promise>",
    ),
    invalid("const obj = { get current() { return cc.state(1) } }", "return"),
    invalid(
      "function outer(){ return () => async () => ({value}) }",
      "return()()<Promise>.value",
      "return()<Promise>.value",
      "return<Promise>.value",
    ),
    invalid(
      "type Box={maybe?: {state: Writable<number>} | null}; const box = (x:Box)=>x",
      "return.maybe.state",
    ),
    invalid("const f=()=> new Map<string, Writable<number>>()", "return<Map>"),
    invalid("const f=()=>({ rows: [value] as const })", "return.rows[]"),
    invalid(
      "const f=():Record<string, Writable<number>>=>({v:value})",
      "return[key]",
    ),
    invalid(
      "interface A { b:B; state:Writable<number> } interface B { a:A } const x=(a:A)=>a; const y=(b:B)=>b",
      "return.state",
      "return.a.state",
    ),
    invalid("const f=()=>({run:()=>value})", "return.run()", "return"),
    invalid("function f<T extends Writable<number>>(x:T) {return x}", "return"),
    invalid("const f=()=>computed(()=>value)", "return.result", "return"),
    invalid(
      "type T = { read(): Promise<Writable<number>> }; function pass(x:T){return x}",
      "return<Promise>",
      "return.read()<Promise>",
    ),
    invalid(
      "declare function read(): cc.State<number>; const getFn=()=>read",
      "return",
      "return()",
    ),
  ],
});
