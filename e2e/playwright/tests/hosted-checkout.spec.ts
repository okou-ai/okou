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
import { capturePaidOnboardingFailure } from "../lib/paid-onboarding-diagnostics";
import {
  completeRunnerOnboarding,
  createRunnerCheckout,
  readRunnerSubscription,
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
  const auth = {
    apiUrl,
    clerkSessionToken,
    organizationId: orgId,
    memberId,
    vercelAutomationBypassSecret: process.env.VERCEL_AUTOMATION_BYPASS_SECRET,
  };
  await completeRunnerOnboarding(auth);
  expect(await readRunnerSubscription(auth)).toBe("none");

  const observation = await observeStripeCheckout(page);
  try {
    const checkoutUrl = await createRunnerCheckout({
      ...auth,
      appUrl: baseURL,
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
          return await readRunnerSubscription({
            ...auth,
            clerkSessionToken: token,
          });
        },
        {
          timeout: 60_000,
          message: "Settle the Pro subscription and paid usage pack",
        },
      )
      .toBe("ready");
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
