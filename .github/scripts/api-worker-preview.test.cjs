const assert = require("node:assert/strict");
const { createRequire } = require("node:module");
const { resolve } = require("node:path");
const { test } = require("node:test");
const {
  identities,
  previewOrigin,
  workerObservability,
} = require("./api-worker-preview.cjs");

test("production and PR API Workers enable Issues, preserving sampling and tail log policy", () => {
  const apps = resolve(__dirname, "../../turbo/apps");
  const { experimental_readRawConfig } = createRequire(
    resolve(apps, "app-worker/package.json"),
  )("wrangler");
  const { rawConfig } = experimental_readRawConfig({
    config: resolve(apps, "api/wrangler.jsonc"),
  });
  const base = rawConfig.observability;
  const original = structuredClone(base);
  for (const ref of ["pr-7", "staging", "production"]) {
    const { api, tail } = workerObservability(base, ref);
    const shared = structuredClone(original);
    if (ref !== "production") shared.traces.head_sampling_rate = 1;
    assert.deepEqual(
      api,
      ref === "staging" ? shared : { ...shared, issues: { enabled: true } },
    );
    assert.deepEqual(tail, {
      ...shared,
      logs: { ...shared.logs, invocation_logs: false },
    });
    assert.equal(tail.issues, undefined);
  }
  assert.deepEqual(base, original);
});

test("CI publishes the exact API peer without renaming Workers or database branches", () => {
  for (const ref of ["pr-59648", "pr-7", "staging"]) {
    assert.equal(previewOrigin(ref), `https://${ref}-api.omby.ai`);
    assert.equal(identities(ref).worker, `okou-api-preview-${ref}`);
    assert.equal(identities(ref).branch, `preview/${ref}`);
  }
});

test("an invalid reference never yields a preview URL", () => {
  for (const ref of [
    "pr-0",
    "pr-01",
    "pr-1.other",
    "pr-7/api",
    "staging@other",
    "production",
    "pr-1\n",
    `pr-${"1".repeat(44)}`,
    ["staging"],
  ]) {
    assert.throws(
      () => previewOrigin(ref),
      /Invalid Worker preview job reference/,
    );
  }
});
