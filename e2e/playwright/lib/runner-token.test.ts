import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { mkdtemp, readFile, readdir, rm, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test, type TestContext } from "node:test";
import { fileURLToPath } from "node:url";

const apiUrl = "https://pr-123-api.omby.ai";
const appUrl = "https://pr-123-app.omby.ai";

async function prepare(
  context: TestContext,
  scenario = "success",
  overrides: NodeJS.ProcessEnv = {},
) {
  const directory = await mkdtemp(join(tmpdir(), "runner-credentials-"));
  context.after(() => rm(directory, { recursive: true, force: true }));
  const result = await new Promise<{
    code: string | number;
    stdout: string;
    stderr: string;
  }>((resolve) => {
    execFile(
      process.execPath,
      [
        "--import",
        "tsx",
        "--import",
        "./playwright/lib/fixtures/runner-api.ts",
        "playwright/runner-token.ts",
        directory,
      ],
      {
        cwd: fileURLToPath(new URL("../../", import.meta.url)),
        timeout: 15_000,
        env: {
          PATH: process.env.PATH,
          JOB_REF: "pr-123",
          GITHUB_RUN_ID: "900",
          GITHUB_RUN_ATTEMPT: "1",
          CLERK_SECRET_KEY: "sk_test_clerk",
          STRIPE_SECRET_KEY: "sk_test_stripe",
          STRIPE_WEBHOOK_SECRET: "whsec_fixture",
          VERCEL_AUTOMATION_BYPASS_SECRET: "private_bypass",
          OKOU_API_BACKEND_URL: apiUrl,
          OKOU_APP_URL: appUrl,
          E2E_RUNNER_CODEX_ORGANIZATION_ID: "org_1",
          E2E_RUNNER_MOCK_CLAUDE_ORGANIZATION_ID: "org_2",
          E2E_RUNNER_CODEX_BUILT_IN_ORGANIZATION_ID: "org_3",
          SCENARIO: scenario,
          ...overrides,
        },
      },
      (error, stdout, stderr) =>
        resolve({ code: error ? (error.code ?? -1) : 0, stdout, stderr }),
    );
  });
  assert.doesNotMatch(result.stderr, /HTTP fixture mismatch/);
  assert.doesNotMatch(
    result.stdout + result.stderr,
    /private_|sk_(test|live)_|whsec_/i,
  );
  if (result.code !== 0) {
    assert.deepEqual(await readdir(directory), []);
  }
  return { directory, ...result };
}

test("the CLI prepares all three roles together without Playwright and waits for purchased credits", async (context) => {
  const { directory, code, stdout, stderr } = await prepare(context);
  assert.equal(code, 0, stderr);
  assert.equal(stdout.match(/POST \/v1\/subscriptions\n/g)?.length, 3);
  assert.equal(stdout.match(/POST \/api\/webhooks\/stripe/g)?.length, 6);
  assert.equal(
    stdout.match(/GET \/api\/billing\/usage-pack-credits/g)?.length,
    9,
  );
  assert.equal(stdout.match(/POST \/api\/user-preferences/g)?.length, 2);
  const roles = [
    "runner-real-codex",
    "runner-mock-claude",
    "runner-real-codex-built-in",
  ];
  for (const [index, role] of roles.entries()) {
    const file = join(directory, `e2e-api-credentials-${role}.json`);
    assert.equal((await stat(file)).mode & 0o777, 0o600);
    assert.deepEqual(JSON.parse(await readFile(file, "utf8")), {
      token: `private_token_${index + 1}`,
      apiUrl,
      appUrl,
    });
  }
});

test("gateway 404s during onboarding, credit lookup and webhook delivery do not restart checkout", async (context) => {
  const { code, stdout, stderr } = await prepare(context, "gateway-404");
  assert.equal(code, 0, stderr);
  assert.equal(stdout.match(/POST \/api\/onboarding\/complete/g)?.length, 4);
  assert.equal(
    stdout.match(/GET \/api\/billing\/usage-pack-credits/g)?.length,
    10,
  );
  assert.equal(
    stdout.match(/POST \/api\/billing\/usage-pack-checkout/g)?.length,
    3,
  );
  assert.equal(stdout.match(/POST \/v1\/subscriptions\n/g)?.length, 3);
  assert.equal(stdout.match(/POST \/api\/webhooks\/stripe/g)?.length, 7);
  assert.equal(stdout.match(/POST \/api\/cli\/auth\/token/g)?.length, 3);
});

for (const [scenario, path, attempts, detail] of [
  ["api-404", "/api/onboarding/complete", 1, "preview_gateway=true, json=true"],
  [
    "unmarked-404",
    "/api/onboarding/complete",
    1,
    "preview_gateway=false, json=false",
  ],
  [
    "purchase-404",
    "/api/billing/usage-pack-checkout",
    1,
    "preview_gateway=true, json=false",
  ],
  [
    "persistent-404",
    "/api/onboarding/complete",
    4,
    "preview_gateway=true, json=false",
  ],
] as const) {
  test(`${scenario} stops after ${attempts} request(s) per account`, async (context) => {
    const { code, stdout, stderr } = await prepare(context, scenario);
    assert.equal(code, 1);
    assert.ok(stderr.includes(`failed with HTTP 404 (${detail})`));
    assert.equal(stdout.split(`POST ${path}\n`).length - 1, 3 * attempts);
    assert.doesNotMatch(stdout, /subscriptions|webhooks|auth\/token/);
  });
}

test("a settled staging retry does not buy a second subscription", async (context) => {
  const result = await prepare(context, "already-paid", {
    JOB_REF: "staging",
    OKOU_API_BACKEND_URL: "https://okou-api-preview-staging.vm0.workers.dev",
    OKOU_APP_URL: "https://staging-app.omby.ai",
  });
  assert.equal(result.code, 0, result.stderr);
  assert.doesNotMatch(result.stdout, /checkout|stripe|subscriptions/);
  assert.equal(result.stdout.match(/POST \/api\/cli\/auth\/token/g)?.length, 3);
});

test("non-test credentials and mismatched preview origins fail before any network request", async (context) => {
  for (const overrides of [
    { CLERK_SECRET_KEY: "sk_live_clerk" },
    { STRIPE_SECRET_KEY: "sk_live_stripe" },
    { STRIPE_WEBHOOK_SECRET: "" },
    { OKOU_API_BACKEND_URL: apiUrl + ".invalid" },
    { OKOU_API_BACKEND_URL: "https://pr-124-api.omby.ai" },
    { OKOU_API_BACKEND_URL: "https://staging-api.omby.ai" },
    { OKOU_API_BACKEND_URL: "https://pr-123-api.omby.ai:8443" },
    { OKOU_API_BACKEND_URL: "https://okou-api-preview-pr-456.vm0.workers.dev" },
    { OKOU_APP_URL: "https://pr-456-app.omby.ai" },
    { E2E_RUNNER_MOCK_CLAUDE_ORGANIZATION_ID: "org_1" },
  ]) {
    const result = await prepare(context, "invalid-environment", overrides);
    assert.equal(result.code, 1);
    assert.equal(result.stdout, "");
    assert.match(result.stderr, /require|distinct/);
  }
});

for (const [scenario, expected, forbidden] of [
  ["wrong-owner", /ownership mismatch/, /POST/],
  ["wrong-session", /activate the expected/, /tokens|onboarding/],
  ["invalid-json", /invalid JSON/, /onboarding/],
  [
    "live-url",
    /hosted Stripe test Checkout session/,
    /checkout\/sessions|payment_methods/,
  ],
  ["live-session", /Checkout does not belong/, /payment_methods/],
  ["wrong-customer", /Checkout does not belong/, /payment_methods/],
  ["wrong-job", /Checkout does not belong/, /payment_methods/],
  ["live-price", /price or quantity/, /payment_methods/],
  ["bad-snapshot", /Checkout does not belong/, /payment_methods/],
  [
    "invalid-stripe-response",
    /Stripe API returned HTTP 502[\s\S]*retrieve Checkout.*StripeAPIError/,
    /payment_methods/,
  ],
  [
    "stripe-error",
    /create subscription.*StripeInvalidRequestError.*HTTP 400, request_id=req_fixture/,
    /webhooks/,
  ],
  ["unpaid", /paid usage pack invoice/, /webhooks/],
  ["unrelated-invoice", /paid usage pack invoice/, /webhooks/],
  [
    "checkout-error",
    /checkout\.session\.completed failed with HTTP 500/,
    /auth\/device/,
  ],
  ["webhook-error", /invoice.paid failed with HTTP 401/, /auth\/device/],
] as const) {
  test(`runner credentials fail closed with safe diagnostics for ${scenario}`, async (context) => {
    const { code, stdout, stderr } = await prepare(context, scenario);
    assert.equal(code, 1);
    assert.match(stderr, expected);
    assert.match(stderr, /runner-real-codex-built-in/);
    assert.doesNotMatch(stdout, forbidden);
    assert.doesNotMatch(stdout, /auth\/token/);
  });
}

test("one unpaid account prevents publishing the whole credential set", async (context) => {
  const { code, stdout, stderr } = await prepare(context, "partial");
  assert.equal(code, 1);
  assert.match(stderr, /runner-mock-claude: .*paid usage pack invoice/);
  assert.doesNotMatch(stderr, /runner-real-codex/);
  assert.equal(stdout.match(/POST \/api\/cli\/auth\/token/g)?.length, 2);
});
