import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import rule from "../rules/no-client-in-state.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const tester = new RuleTester({
  languageOptions: {
    parserOptions: {
      tsconfigRootDir: import.meta.dirname,
      projectService: { allowDefaultProject: ["api-client.ts"] },
    },
  },
});
function sample(body: string) {
  return {
    filename: "api-client.ts",
    code: `
    import {state as cell, computed} from "ccstate";
    import * as cc from "ccstate";
    type ContractClient = { list(): Promise<string[]> };
    type ApiClientFactory = (name: string) => ContractClient;
    declare const factory: ApiClientFactory;
    ${body}`,
  };
}
function invalid(body: string) {
  return { ...sample(body), errors: [{ messageId: "client" as const }] };
}

tester.run("no-client-in-state", rule, {
  valid: [
    sample("cell((name:string) => name); cell<Promise<string> | null>(null)"),
    sample("const state = (value: unknown) => value; state(factory)"),
    sample("cell({request: 'open'}); computed(() => factory('items').list())"),
    sample("cell<((name: string) => Promise<void>) | null>(null)"),
    sample("cell<{ owner: AbortSignal; element: HTMLElement } | null>(null)"),
  ],
  invalid: [
    invalid("cc.state(factory)"),
    invalid("declare const client: ReturnType<ApiClientFactory>; cell(client)"),
    invalid(
      "type ClientRouter = Record<string, unknown>; const create = <T extends ClientRouter>(contract:T) => contract; cell(create)",
    ),
    invalid(
      "cell<{read?: (args:{client:ApiClientFactory | null})=>void} | null>(null)",
    ),
    invalid(
      "type Reader = (c: ApiClientFactory) => Promise<void>; cell<Reader | null>(null)",
    ),
    invalid(
      "function open(signal: AbortSignal){return {read(c: ApiClientFactory) {signal.throwIfAborted();return c('items').list()}}} cell<ReturnType<typeof open> | null>(null)",
    ),
    invalid(
      "interface Args { client: ApiClientFactory }; cc.state<{request(args: Args): void} | null>(null)",
    ),
  ],
});
