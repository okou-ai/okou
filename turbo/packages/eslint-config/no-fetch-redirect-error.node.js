import assert from "node:assert/strict";
import test from "node:test";

import { Linter } from "eslint";
import tseslint from "typescript-eslint";

import { noFetchRedirectError } from "./no-fetch-redirect-error.js";

const plugin = {
  rules: {
    "no-fetch-redirect-error": noFetchRedirectError,
  },
};

function lint(code) {
  const linter = new Linter();
  return linter.verify(code, [
    {
      languageOptions: {
        ecmaVersion: "latest",
        sourceType: "module",
        parser: tseslint.parser,
      },
      plugins: { okou: plugin },
      rules: {
        "okou/no-fetch-redirect-error": "error",
      },
    },
  ]);
}

test("allows fetch without a redirect option", () => {
  assert.deepEqual(lint("fetch(url, { signal });"), []);
});

test("allows explicit follow and manual redirect modes", () => {
  assert.deepEqual(
    lint(`
      fetch(url, { redirect: "follow" });
      fetch(url, { redirect: "manual" });
      new Request(url, { redirect: "manual" });
    `),
    [],
  );
});

test("reports redirect: 'error' in fetch, Request, and option objects", () => {
  for (const code of [
    'fetch(url, { signal, redirect: "error" });',
    'new Request(url, { redirect: "error" });',
    'const init: RequestInit = { redirect: "error" };',
    'const init = { "redirect": "error" };',
    'const init = { ["redirect"]: `error` };',
    'fetch(url, { redirect: "error" as const });',
    'fetch(url, { redirect: "error" satisfies RequestRedirect });',
    'init.redirect = "error";',
    'init["redirect"] = "error";',
  ]) {
    const messages = lint(code);
    assert.equal(messages.length, 1, `expected violation for: ${code}`);
    assert.equal(messages[0].messageId, "noFetchRedirectError");
  }
});

test("does not flag destructuring defaults or unrelated properties", () => {
  assert.deepEqual(
    lint(`
      const { redirect = "error" } = options;
      const config = { onUnhandledRequest: "error" };
      void redirect;
      void config;
    `),
    [],
  );
});
