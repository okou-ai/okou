import { command } from "ccstate";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { isPublishedAccount } from "../services/model-provider-account.service";
import { readPersonalSubscriptions$ } from "../services/personal-subscription-read";
import type { RouteEntry } from "../route-entry";

const listAccounts$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  return await set(
    readPersonalSubscriptions$,
    { orgId: auth.orgId, userId: auth.userId },
    signal,
  );
});

const listInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { modelProviders } = await set(listAccounts$, signal);
  return {
    status: 200 as const,
    body: {
      modelProviders:
        get(organizationAuthContext$).tokenType === "session"
          ? modelProviders
          : modelProviders.filter(isPublishedAccount),
    },
  };
});

const listSubscriptionsInner$ = command(
  async ({ set }, signal: AbortSignal) => {
    const { modelProviders } = await set(listAccounts$, signal);
    return {
      status: 200 as const,
      body: { subscriptions: modelProviders.filter(isPublishedAccount) },
    };
  },
);

const listAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

export const meModelProvidersListRoutes: readonly RouteEntry[] = [
  {
    route: personalModelProvidersMainContract.list,
    handler: authRoute(listAuthOptions, listInner$),
  },
];

export const meThirdPartySubscriptionsListRoutes: readonly RouteEntry[] = [
  {
    route: thirdPartySubscriptionsMainContract.list,
    handler: authRoute(
      { ...listAuthOptions, oauthScope: "okou:subscription:read" },
      listSubscriptionsInner$,
    ),
  },
];
