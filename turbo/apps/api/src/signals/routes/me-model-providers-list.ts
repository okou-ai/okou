import { command } from "ccstate";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";

import { organizationAuthContext$ } from "../auth/auth-context";
import { bindAuth } from "../auth/auth-route";
import { queryOf } from "../context/request";
import { refreshPersonalModelProviderSubscriptionUsage$ } from "../services/model-provider-subscription-usage.service";
import { personalModelProviderAccountsWithUsageCache } from "../services/model-provider-account.service";
import type { RouteEntry } from "../route-entry";

const accountsWithCache$ = personalModelProviderAccountsWithUsageCache(
  organizationAuthContext$,
);

const listAccounts$ = command(
  async ({ get, set }, forceRefresh: boolean, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { result, usageCacheByAccountId } = await get(accountsWithCache$);
    signal.throwIfAborted();
    const refreshed = await set(
      refreshPersonalModelProviderSubscriptionUsage$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        result,
        usageCacheByAccountId,
        forceRefresh,
      },
      signal,
    );
    signal.throwIfAborted();
    return refreshed;
  },
);

const listInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const query = get(queryOf(personalModelProvidersMainContract.list));
  return {
    status: 200 as const,
    body: await set(listAccounts$, query.refresh === "true", signal),
  };
});

const listSubscriptionsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const query = get(queryOf(thirdPartySubscriptionsMainContract.list));
    const result = await set(listAccounts$, query.refresh === "true", signal);
    return {
      status: 200 as const,
      body: { subscriptions: result.modelProviders },
    };
  },
);

const listAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "subscription:read",
} as const;

const listProvidersRoute = bindAuth(listAuthOptions);

export const meModelProvidersListRoutes: readonly RouteEntry[] = [
  listProvidersRoute(personalModelProvidersMainContract.list, listInner$),
];

const listSubscriptionsRoute = bindAuth({
  ...listAuthOptions,
  oauthScope: "okou:subscription:read",
});

export const meThirdPartySubscriptionsListRoutes: readonly RouteEntry[] = [
  listSubscriptionsRoute(
    thirdPartySubscriptionsMainContract.list,
    listSubscriptionsInner$,
  ),
];
