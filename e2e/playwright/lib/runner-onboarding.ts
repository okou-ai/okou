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

// Free onboarding bonuses do not establish that the invoice granted the
// purchasing member a usage pack. Check both before and after Checkout.
export async function readRunnerSubscription(
  options: RunnerOnboardingOptions & {
    readonly organizationId: string;
    readonly memberId: string;
  },
): Promise<"none" | "pending" | "ready"> {
  const [status, credits] = await Promise.all([
    requestRunnerApi(options, "/api/billing/status"),
    requestRunnerApi(options, "/api/billing/usage-pack-credits"),
  ]);
  if (!isObject(status) || status.orgId !== options.organizationId) {
    throw new RunnerApiError(
      "Runner billing organization does not match Clerk",
    );
  }
  if (
    !isObject(credits) ||
    !Array.isArray(credits.memberCredits) ||
    typeof credits.purchasedCredits !== "number" ||
    !Number.isSafeInteger(credits.purchasedCredits) ||
    credits.purchasedCredits < 0
  ) {
    throw new RunnerApiError(
      "Runner usage pack returned an invalid admin balance",
    );
  }
  if (
    status.hasSubscription === false &&
    status.subscriptionStatus === null &&
    credits.hasUsagePack === false &&
    credits.purchasedCredits === 0
  ) {
    return "none";
  }
  return status.tier === "pro" &&
    status.onboardingPaymentPending === false &&
    status.restrictedBuiltInModels === false &&
    status.status === "active" &&
    status.hasSubscription === true &&
    status.subscriptionStatus === "active" &&
    credits.hasUsagePack === true &&
    credits.purchasedCredits > 0 &&
    credits.memberCredits.some(
      (member: unknown) =>
        isObject(member) &&
        member.memberId === options.memberId &&
        member.purchasedCredits === credits.purchasedCredits,
    )
    ? "ready"
    : "pending";
}

async function requestRunnerApi(
  options: RunnerOnboardingOptions,
  path: string,
  body?: unknown,
): Promise<unknown> {
  const headers = previewHeaders(options.vercelAutomationBypassSecret);
  headers.set("Authorization", `Bearer ${options.clerkSessionToken}`);
  headers.set("x-client-request-id", randomUUID());
  return await requestJson(path, new URL(path, options.apiUrl), {
    method: body === undefined ? "GET" : "POST",
    retryPreview404: body === undefined || path === "/api/onboarding/complete",
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
}
