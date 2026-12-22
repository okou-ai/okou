import { webhookSubscriptionUsageContract } from "@okouai/api-contracts/contracts/webhooks";
import { command } from "ccstate";

import { verifyFirewallToken } from "../auth/tokens";
import { authorization$, request$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { publishSubscriptionUsageWebhook$ } from "../services/runner-subscription-usage.service";

const subscriptionUsageBody$ = bodyResultOf(
  webhookSubscriptionUsageContract.publish,
);

const missingAuthorizationResponse = Object.freeze({
  status: 401 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Missing authorization",
      code: "UNAUTHORIZED",
    }),
  }),
});

const invalidTokenResponse = Object.freeze({
  status: 401 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Invalid token",
      code: "UNAUTHORIZED",
    }),
  }),
});

const publishSubscriptionUsageRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const authHeader = get(authorization$);
    const token = authHeader?.startsWith("Bearer ")
      ? authHeader.slice("Bearer ".length)
      : null;
    if (!token) {
      return missingAuthorizationResponse;
    }
    const auth = verifyFirewallToken(token);
    if (!auth) {
      return invalidTokenResponse;
    }

    const bodyResult = await get(subscriptionUsageBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const result = await set(
      publishSubscriptionUsageWebhook$,
      {
        auth,
        body: bodyResult.data,
        retryAfter: get(request$).header("x-upstream-retry-after"),
      },
      signal,
    );
    return { status: 200 as const, body: result };
  },
);

export const webhooksSubscriptionUsageRoutes: readonly RouteEntry[] = [
  {
    route: webhookSubscriptionUsageContract.publish,
    handler: publishSubscriptionUsageRoute$,
  },
];
