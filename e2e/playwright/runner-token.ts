import { randomUUID } from "node:crypto";
import { mkdir, rename, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";

import Stripe from "stripe";

import { resolveApiBackendUrl } from "./api-backend-url";
import { RunnerApiError } from "./lib/api-response";
import { issueCliToken } from "./lib/cli-token";
import { createRunnerSession } from "./lib/runner-clerk";
import {
  completeRunnerOnboarding,
  createRunnerCheckout,
  enableRunnerDebugCapture,
  readRunnerSubscription,
} from "./lib/runner-onboarding";
import { createRunnerCheckoutProvisioner } from "./lib/runner-stripe";

function required(name: string): string {
  const value = process.env[name];
  if (!value) {
    throw new RunnerApiError(`${name} environment variable is required`);
  }
  return value;
}

function failureMessage(error: unknown): string {
  if (error instanceof RunnerApiError) {
    return error.message;
  }
  if (error instanceof Stripe.errors.StripeError) {
    const requestId = /^req_[a-zA-Z0-9]+$/.test(error.requestId)
      ? error.requestId
      : "unavailable";
    return `Stripe request failed (HTTP ${error.statusCode ?? "unavailable"}, request_id=${requestId})`;
  }
  return "Unexpected runner credential preparation failure";
}

async function main(): Promise<void> {
  const outputDirectory = process.argv[2];
  if (!outputDirectory) {
    throw new RunnerApiError("Usage: runner-token.ts <output-directory>");
  }
  const jobRef = required("JOB_REF");
  const clerkSecretKey = required("CLERK_SECRET_KEY");
  required("OKOU_API_BACKEND_URL");
  const apiUrl = resolveApiBackendUrl();
  const appUrl = required("OKOU_APP_URL");
  // Match the exact origins produced by the API and App preview deploys.
  // Validate the entire job before the first Clerk session or billing write.
  if (
    !/^(pr-[1-9]\d*|staging)$/.test(jobRef) ||
    apiUrl !== `https://okou-api-preview-${jobRef}.vm0.workers.dev` ||
    appUrl !== `https://${jobRef}-app.omby.ai` ||
    !/^sk_test_[a-zA-Z0-9_-]+$/.test(clerkSecretKey)
  ) {
    throw new RunnerApiError(
      "Runner credentials require matching preview URLs and a Clerk test key",
    );
  }
  const vercelAutomationBypassSecret =
    process.env.VERCEL_AUTOMATION_BYPASS_SECRET;
  const settleCheckout = createRunnerCheckoutProvisioner({
    jobRef,
    apiUrl,
    vercelAutomationBypassSecret,
    stripeSecretKey: required("STRIPE_SECRET_KEY"),
    webhookSecret: required("STRIPE_WEBHOOK_SECRET"),
  });
  const targets = [
    {
      role: "runner-real-codex",
      organizationId: required("E2E_RUNNER_CODEX_ORGANIZATION_ID"),
      checkModelRoute: true,
    },
    {
      role: "runner-mock-claude",
      organizationId: required("E2E_RUNNER_MOCK_CLAUDE_ORGANIZATION_ID"),
      checkModelRoute: true,
    },
    {
      role: "runner-real-codex-built-in",
      organizationId: required("E2E_RUNNER_CODEX_BUILT_IN_ORGANIZATION_ID"),
      checkModelRoute: false,
    },
  ] as const;
  const organizations = targets.map((target) => target.organizationId);
  if (
    organizations.some((id) => !/^org_[a-zA-Z0-9_]+$/.test(id)) ||
    new Set(organizations).size !== targets.length
  ) {
    throw new RunnerApiError("Expected three distinct runner organizations");
  }

  await mkdir(outputDirectory, { recursive: true });
  const results = await Promise.allSettled(
    targets.map(async ({ role, organizationId, checkModelRoute }) => {
      console.log("Starting runner E2E API provisioning", role);
      const session = await createRunnerSession(
        clerkSecretKey,
        role,
        organizationId,
      );
      const options = {
        apiUrl,
        appUrl,
        organizationId,
        vercelAutomationBypassSecret,
        ...session,
      };
      await completeRunnerOnboarding(options);

      // An earlier attempt may already have activated the subscription. Never
      // start another purchase while waiting for the original credit grant.
      const state = await readRunnerSubscription(options);
      if (state === "none") {
        const checkoutUrl = await createRunnerCheckout(options);
        await settleCheckout(checkoutUrl, organizationId);
      }
      if (state !== "ready") {
        await waitForRunnerSubscription(options);
      }
      if (checkModelRoute) {
        await enableRunnerDebugCapture(options);
      }
      const token = await issueCliToken(options);
      console.log("Finished runner E2E API provisioning", role);
      return { role, token };
    }),
  );
  const failures = results.flatMap((result, index) =>
    result.status === "rejected"
      ? [`${targets[index].role}: ${failureMessage(result.reason)}`]
      : [],
  );
  if (failures.length) {
    throw new RunnerApiError(failures.join("\n"));
  }

  for (const result of results) {
    if (result.status === "fulfilled") {
      const { role, token } = result.value;
      const outputFile = join(
        outputDirectory,
        `e2e-api-credentials-${role}.json`,
      );
      const temporary = `${outputFile}.${randomUUID()}.tmp`;
      try {
        await writeFile(
          temporary,
          `${JSON.stringify({ token, apiUrl, appUrl }, null, 2)}\n`,
          { flag: "wx", mode: 0o600 },
        );
        await rename(temporary, outputFile);
      } finally {
        await rm(temporary, { force: true });
      }
      console.log("Generated runner E2E API credential", role);
    }
  }
}

async function waitForRunnerSubscription(
  options: Parameters<typeof readRunnerSubscription>[0],
): Promise<void> {
  const deadline = Date.now() + 60_000;
  let interval = 250;
  do {
    if ((await readRunnerSubscription(options)) === "ready") {
      return;
    }
    await delay(interval);
    interval = Math.min(interval * 2, 4_000);
  } while (Date.now() < deadline);
  throw new RunnerApiError(
    "Timed out waiting for an active Pro subscription and purchased usage pack credits",
  );
}

void main().catch((error: unknown) => {
  console.error(failureMessage(error));
  process.exitCode = 1;
});
