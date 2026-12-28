const assert = require("node:assert/strict");
const { test } = require("node:test");
const { identities, previewOrigin } = require("./api-worker-preview.cjs");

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
