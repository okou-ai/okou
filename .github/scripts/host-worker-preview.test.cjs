const assert = require("node:assert/strict");
const { test } = require("node:test");
const { readFileSync, existsSync } = require("node:fs");
const { resolve } = require("node:path");
const { createRequire } = require("node:module");
const { hostConfig, deployHost } = require("./host-worker-preview.cjs");
const { previewOrigin } = require("./api-worker-preview.cjs");

const root = resolve(__dirname, "../..");
const worker = resolve(root, "turbo/apps/host-worker");
const { experimental_readRawConfig } = createRequire(
  resolve(worker, "package.json"),
)("wrangler");
const { rawConfig } = experimental_readRawConfig({
  config: resolve(worker, "wrangler.jsonc"),
});
const account = "0".repeat(32);

function runtime(ref) {
  return {
    ENV: "preview",
    OKOU_PREVIEW_JOB_REF: ref,
    OKOU_API_BACKEND_URL: previewOrigin(ref),
    APP_URL: `https://${ref}-app.omby.ai`,
    OKOU_PUBLIC_HOST_DOMAIN: "sites.vm7.io",
    OKOU_HOST_SCHEME: "https",
    PUBLIC_ARTIFACT_SHARES_BASE_URL: `https://files--${ref}.sites.vm7.io`,
    R2_ACCOUNT_ID: account,
    R2_HOSTED_SITES_BUCKET_NAME: "vm0-hosted-sites-dev",
    R2_USER_ARTIFACTS_BUCKET_NAME: "user-artifact-dev",
    R2_PRIVATE_ARTIFACTS_BUCKET_NAME: "user-artifact-private-dev",
  };
}

test("a failed preview upload leaves no config and cannot claim staging or production", () => {
  const ref = "pr-60216";
  const config = hostConfig(
    ref,
    runtime(ref),
    rawConfig,
    account,
    previewOrigin(ref),
  );
  let file;
  let secretFile;
  const secret = "test-only-preview-value";
  assert.throws(
    () => deployHost(config, "", root),
    /Missing preview API credential/,
  );
  assert.throws(
    () =>
      deployHost(config, secret, root, (_, args) => {
        secretFile = args[args.indexOf("--secrets-file") + 1];
        assert.deepEqual(JSON.parse(readFileSync(secretFile, "utf8")), {
          VERCEL_AUTOMATION_BYPASS_SECRET: secret,
        });
        assert.ok(!args.join(" ").includes(secret));
        file = args[args.indexOf("--config") + 1];
        const upload = JSON.parse(readFileSync(file, "utf8"));
        assert.ok(!JSON.stringify(upload).includes(secret));
        assert.equal(upload.name, "okou-host-preview-pr-60216");
        assert.deepEqual(upload.routes, [
          { pattern: "*--pr-60216.sites.vm7.io/*", zone_name: "vm7.io" },
        ]);
        assert.equal(upload.vars.HOSTED_SITE_API_ORIGIN, previewOrigin(ref));
        assert.equal(
          upload.vars.HOSTED_SITE_AUTH_URL,
          `${runtime(ref).APP_URL}/hosted-site-authorize`,
        );
        assert.equal(upload.workers_dev, false);
        throw new Error("simulated upload failure");
      }),
    /simulated upload failure/,
  );
  assert.equal(existsSync(file), false);
  assert.equal(existsSync(secretFile), false);
});

test("reject cross-environment API and bucket bindings before uploading", () => {
  const build = (values) =>
    hostConfig("staging", values, rawConfig, account, previewOrigin("staging"));
  const staging = runtime("staging");
  assert.equal(
    build(staging).vars.PUBLIC_ARTIFACT_HOST,
    "files--staging.sites.vm7.io",
  );
  assert.throws(() =>
    build({ ...staging, OKOU_API_BACKEND_URL: previewOrigin("pr-60216") }),
  );
  assert.throws(() =>
    build({ ...staging, R2_HOSTED_SITES_BUCKET_NAME: "vm0-hosted-sites" }),
  );
});

test("closed PR cleanup verifies the Host Worker's authority before removing any Worker", async (t) => {
  const { main } = require("./api-worker-preview.cjs");
  const workerRequire = createRequire(resolve(worker, "package.json"));
  const { http, HttpResponse } = workerRequire("msw");
  const { setupServer } = workerRequire("msw/node");
  const ref = "pr-60216";
  const env = process.env;
  const cf = `https://api.cloudflare.com/client/v4/accounts/${account}`;
  const removed = [];
  let origin = previewOrigin("staging");
  const success = (result) => HttpResponse.json({ success: true, result });
  const server = setupServer(
    http.get("https://api.github.com/repos/example/repo/pulls/60216", () =>
      HttpResponse.json({ state: "closed" }),
    ),
    http.get(`${cf}/hyperdrive/configs`, () => success([])),
    http.get(`${cf}/workers/scripts/okou-host-preview-${ref}/settings`, () =>
      success({
        bindings: [
          { type: "plain_text", name: "OKOU_PREVIEW_JOB_REF", text: ref },
          { type: "plain_text", name: "HOSTED_SITE_API_ORIGIN", text: origin },
        ],
      }),
    ),
    http.delete(`${cf}/workers/scripts/:name`, ({ params }) => {
      removed.push(params.name);
      return success(null);
    }),
  );
  server.listen({ onUnhandledRequest: "error" });
  t.after(() => {
    process.env = env;
    server.close();
  });
  process.env = {
    JOB_REF: ref,
    GH_TOKEN: "test",
    GITHUB_REPOSITORY: "example/repo",
    CLOUDFLARE_ACCOUNT_ID: account,
    CLOUDFLARE_API_TOKEN: "test",
  };
  for (origin of [
    previewOrigin("staging"),
    "https://okou-api-preview-pr-60217.vm0.workers.dev",
  ]) {
    await assert.rejects(main("cleanup"), /does not belong/);
    assert.deepEqual(removed, []);
  }
  for (origin of [
    previewOrigin(ref),
    `https://okou-api-preview-${ref}.vm0.workers.dev`,
  ]) {
    await main("cleanup");
    assert.deepEqual(removed.splice(0), [
      `okou-host-preview-${ref}`,
      `okou-api-preview-${ref}`,
      `okou-api-preview-${ref}-chat-tail`,
    ]);
  }
});
