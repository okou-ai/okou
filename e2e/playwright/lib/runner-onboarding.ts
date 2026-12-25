import { randomUUID } from "node:crypto";

import {
  isObject,
  previewHeaders,
  requestJson,
  RunnerApiError,
} from "./api-response";

interface RunnerOnboardingOptions {
  readonly apiUrl: string;
  readonly clerkSessionToken: string;
  readonly vercelAutomationBypassSecret?: string;
}

export async function completeRunnerOnboarding(
  options: RunnerOnboardingOptions,
): Promise<void> {
  const result = await requestRunnerApi(
    options,
    "/api/onboarding/complete",
    {},
  );
  if (
    !isObject(result) ||
    result.onboardingComplete !== true ||
    result.needsOnboarding !== false
  ) {
    throw new RunnerApiError(
      "Runner onboarding did not return completed onboarding",
    );
  }
}

/** The route checks need the completion snapshot. Only a Clerk session can opt in. */
export async function enableRunnerDebugCapture(
  options: RunnerOnboardingOptions,
): Promise<void> {
  await requestRunnerApi(options, "/api/feature-switches", {
    switches: { _debug: true },
  });
  const result = await requestRunnerApi(options, "/api/user-preferences", {
    debugRunDuration: "1h",
  });
  if (
    !isObject(result) ||
    typeof result.debugRunUntil !== "string" ||
    !(Date.parse(result.debugRunUntil) > Date.now())
  ) {
    throw new RunnerApiError(
      "Runner debug capture did not return an active window",
    );
  }
}

export async function createRunnerCheckout(
  options: RunnerOnboardingOptions & {
    readonly appUrl: string;
    readonly memberId: string;
  },
): Promise<string> {
  const result = await requestRunnerApi(
    options,
    "/api/billing/usage-pack-checkout",
    {
      tier: "pro",
      memberUsagePacks: [{ memberId: options.memberId, usagePackUsd: 20 }],
      successUrl: new URL(
        "/?billing=pro&billing_session_id={CHECKOUT_SESSION_ID}",
        options.appUrl,
      ).toString(),
      cancelUrl: new URL("/", options.appUrl).toString(),
    },
  );
  if (!isObject(result) || typeof result.url !== "string") {
    throw new RunnerApiError("Runner checkout did not return a checkout URL");
  }
  const url = URL.parse(result.url);
  if (
    url?.origin !== "https://checkout.stripe.com" ||
    url.username ||
    url.password
  ) {
    throw new RunnerApiError(
      "Runner checkout did not return hosted Stripe Checkout",
    );
  }
  return url.toString();
}

export async function readRunnerPaidEntitlement(
  options: RunnerOnboardingOptions,
): Promise<boolean> {
  return isPaid(await readBillingStatus(options));
}

async function readBillingStatus(options: RunnerOnboardingOptions) {
  const result = await requestRunnerApi(options, "/api/billing/status");
  if (!isObject(result) || typeof result.tier !== "string") {
    throw new RunnerApiError(
      "Runner billing status returned an invalid response",
    );
  }
  return result;
}

function isPaid(result: Record<string, unknown>): boolean {
  return (
    result.tier === "pro" &&
    result.onboardingPaymentPending === false &&
    result.restrictedBuiltInModels === false
  );
}

// The workspace can have free or promotional credits even when invoice.paid
// has not granted the runner's usage pack. Check the admin's own balance.
export async function readRunnerSubscription(
  options: RunnerOnboardingOptions & {
    readonly organizationId: string;
    readonly memberId: string;
  },
): Promise<"none" | "pending" | "ready"> {
  const status = await readBillingStatus(options);
  if (status.orgId !== options.organizationId) {
    throw new RunnerApiError(
      "Runner billing organization does not match Clerk",
    );
  }
  if (status.hasSubscription === false) {
    return "none";
  }
  if (
    !isPaid(status) ||
    status.status !== "active" ||
    status.hasSubscription !== true ||
    status.subscriptionStatus !== "active"
  ) {
    return "pending";
  }

  const credits = await requestRunnerApi(
    options,
    "/api/billing/usage-pack-credits",
  );
  if (!isObject(credits) || !Array.isArray(credits.memberCredits)) {
    throw new RunnerApiError(
      "Runner usage pack returned an invalid admin balance",
    );
  }
  const purchased = credits.purchasedCredits;
  return credits.hasUsagePack === true &&
    typeof purchased === "number" &&
    Number.isSafeInteger(purchased) &&
    purchased > 0 &&
    credits.memberCredits.some(
      (member: unknown) =>
        isObject(member) &&
        member.memberId === options.memberId &&
        member.purchasedCredits === purchased,
    )
    ? "ready"
    : "pending";
}

async function requestRunnerApi(
  options: RunnerOnboardingOptions,
  path: string,
  body?: unknown,
): Promise<unknown> {
  const headers = previewHeaders(
    options.vercelAutomationBypassSecret ??
      process.env.VERCEL_AUTOMATION_BYPASS_SECRET,
  );
  headers.set("Authorization", `Bearer ${options.clerkSessionToken}`);
  headers.set("x-client-request-id", randomUUID());
  return await requestJson(path, new URL(path, options.apiUrl), {
    method: body === undefined ? "GET" : "POST",
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
}
