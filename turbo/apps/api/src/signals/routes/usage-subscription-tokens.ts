import { usageSubscriptionTokensContract } from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";

import { optionalEnv } from "../../lib/env";
import {
  badRequestMessage,
  notConfigured,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { querySubscriptionTokenUsage$ } from "../services/usage-subscription-tokens.service";
import { isValidTimeZone } from "../utils";

const featureContext$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);

const getSubscriptionTokensInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const features = await get(featureContext$);
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.UsageSubscriptionTokens, features)) {
      return notFound("Not found");
    }

    const query = get(queryOf(usageSubscriptionTokensContract.get));
    if (!isValidTimeZone(query.tz)) {
      return badRequestMessage(`Invalid timezone: ${query.tz}`);
    }

    const axiomToken = optionalEnv("AXIOM_USAGE_QUERY_TOKEN")?.trim();
    if (!axiomToken) {
      return notConfigured("Subscription token usage is not configured");
    }

    const auth = get(organizationAuthContext$);
    const result = await set(
      querySubscriptionTokenUsage$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        range: query.range,
        tz: query.tz,
        axiomToken,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!result.ok) {
      return providerUnavailable(
        "Subscription token usage is temporarily unavailable",
      );
    }
    return { status: 200 as const, body: result.body };
  },
);

const authenticatedGetSubscriptionTokens$ = authRoute(
  {
    accept: ["session", "agent"],
    requiredCapability: "subscription-usage:read",
    requireOrganization: true,
    missingOrganizationStatus: 401,
  },
  getSubscriptionTokensInner$,
);

const getSubscriptionTokens$ = command(async ({ set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const response = await set(authenticatedGetSubscriptionTokens$, signal);
  signal.throwIfAborted();
  return response;
});

export const usageSubscriptionTokensRoutes: readonly RouteEntry[] = [
  {
    route: usageSubscriptionTokensContract.get,
    handler: getSubscriptionTokens$,
  },
];
