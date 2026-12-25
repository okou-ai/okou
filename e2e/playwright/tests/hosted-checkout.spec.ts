import { basename } from "node:path";
import type { Page, TestInfo } from "@playwright/test";

import { resolveApiBackendUrl } from "../api-backend-url";
import { expect, test } from "../fixtures";
import { expectClerkTestInstance, refreshClerkSessionToken } from "../lib/auth";
import {
  createUser,
  generateTestEmail,
  prepareOrganizationProvisioner,
} from "../lib/clerk-api";
import { authHeadersForToken } from "../lib/onboarding";
import { capturePaidOnboardingFailure } from "../lib/paid-onboarding-diagnostics";
import {
  completeRunnerOnboarding,
  createRunnerCheckout,
} from "../lib/runner-onboarding";
import { signInRunnerWithDiagnostics } from "../lib/runner-sign-in";
import { submitHostedCheckout } from "../lib/stripe-checkout";
import { observeStripeCheckout } from "../lib/stripe-checkout-observation";

test("hosted Stripe Checkout activates Pro and credits the purchasing member", async ({
  page,
  baseURL,
}, testInfo) => {
  const apiUrl = resolveApiBackendUrl();
  const job = process.env.JOB_REF;
  if (
    !job ||
    !/^(pr-[1-9]\d*|staging)$/u.test(job) ||
    baseURL !== `https://${job}-app.omby.ai` ||
    apiUrl !== `https://okou-api-preview-${job}.vm0.workers.dev` ||
    !process.env.CLERK_SECRET_KEY?.startsWith("sk_test_")
  ) {
    throw new Error(
      "Hosted Checkout requires matching previews and a Clerk test instance",
    );
  }

  // This role has a fresh nonce per test and participates in recorded cleanup.
  const createOrganization = await prepareOrganizationProvisioner();
  const email = generateTestEmail("playwright");
  const memberId = await createUser(email);
  const orgId = await createOrganization(
    "E2E Hosted Checkout",
    memberId,
    "playwright",
  );
  const session = { activeOrganizationId: orgId };
  const diagnosticPath = testInfo.outputPath("hosted-checkout-sign-in.json");
  const clerkSessionToken = await signInRunnerWithDiagnostics(
    page,
    email,
    baseURL,
    {
      ...session,
      diagnosticPath,
      expectedAppBuildSha: process.env.OKOU_EXPECTED_APP_BUILD_SHA,
    },
  ).catch(async (error: unknown) => {
    await attachDiagnostic(testInfo, diagnosticPath);
    throw error;
  });
  await expectCheckoutMember(page, memberId);
  const auth = { apiUrl, clerkSessionToken };
  await completeRunnerOnboarding(auth);
  expect(await readBilling(apiUrl, clerkSessionToken)).toMatchObject({
    orgId,
    hasSubscription: false,
    subscriptionStatus: null,
    hasUsagePack: false,
    hasPurchasedCredits: false,
  });

  const observation = await observeStripeCheckout(page);
  try {
    const checkoutUrl = await createRunnerCheckout({
      ...auth,
      appUrl: baseURL,
      memberId,
    });
    await submitHostedCheckout(page, checkoutUrl, baseURL);

    await refreshClerkSessionToken(page, session);
    await expectCheckoutMember(page, memberId);
    await expect
      .poll(
        async () => {
          const token = await page.evaluate(() =>
            window.Clerk?.session?.getToken(),
          );
          if (!token) {
            throw new Error("Missing Clerk session after hosted Checkout");
          }
          return await readBilling(apiUrl, token);
        },
        {
          timeout: 60_000,
          message: "Settle the Pro subscription and paid usage pack",
        },
      )
      .toMatchObject({
        orgId,
        tier: "pro",
        status: "active",
        hasSubscription: true,
        subscriptionStatus: "active",
        onboardingPaymentPending: false,
        restrictedBuiltInModels: false,
        hasUsagePack: true,
        hasPurchasedCredits: true,
      });
  } catch (error) {
    try {
      const paths = await capturePaidOnboardingFailure(
        page,
        "hosted-checkout.json",
        testInfo.outputDir,
        observation.snapshot(),
      );
      for (const path of paths) {
        await attachDiagnostic(testInfo, path);
      }
    } catch {
      console.warn("Unable to capture hosted Checkout diagnostics");
    }
    throw error;
  } finally {
    observation.dispose();
  }
});

async function attachDiagnostic(
  testInfo: TestInfo,
  path: string,
): Promise<void> {
  try {
    await testInfo.attach(basename(path), { path });
  } catch {
    // A missing artifact must not replace the sign-in or payment error.
    console.warn("Unable to attach hosted Checkout diagnostic");
  }
}

async function expectCheckoutMember(
  page: Page,
  memberId: string,
): Promise<void> {
  await expectClerkTestInstance(page);
  expect(await page.evaluate(() => window.Clerk?.user?.id)).toBe(memberId);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

async function readBilling(apiUrl: string, token: string) {
  async function read(path: string): Promise<Record<string, unknown>> {
    const response = await fetch(new URL(path, apiUrl), {
      headers: authHeadersForToken(token),
      redirect: "error",
      signal: AbortSignal.timeout(15_000),
    });
    if (!response.ok) {
      await response.body?.cancel();
      throw new Error(`${path} returned HTTP ${response.status}`);
    }
    const body: unknown = await response.json();
    if (!isRecord(body)) throw new Error(`Invalid response from ${path}`);
    return body;
  }

  const [status, credits] = await Promise.all([
    read("/api/billing/status"),
    read("/api/billing/usage-pack-credits"),
  ]);
  // A new workspace can have bonus credits before it buys a usage pack.
  const purchased = credits.purchasedCredits;
  if (
    typeof purchased !== "number" ||
    !Number.isSafeInteger(purchased) ||
    purchased < 0
  ) {
    throw new Error("Invalid purchased credit balance");
  }
  return {
    orgId: status.orgId,
    tier: status.tier,
    status: status.status,
    hasSubscription: status.hasSubscription,
    subscriptionStatus: status.subscriptionStatus,
    onboardingPaymentPending: status.onboardingPaymentPending,
    restrictedBuiltInModels: status.restrictedBuiltInModels,
    hasUsagePack: credits.hasUsagePack,
    hasPurchasedCredits: purchased > 0,
  };
}
