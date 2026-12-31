import { command } from "ccstate";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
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

const listInner$ = command(async ({ set }, signal: AbortSignal) => {
  return {
    status: 200 as const,
    body: { modelProviders: (await set(listAccounts$, signal)).modelProviders },
  };
});

const listSubscriptionsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const result = await set(listAccounts$, signal);
    return {
      status: 200 as const,
      body: {
        subscriptions: result.modelProviders,
        ...(get(organizationAuthContext$).tokenType === "session" &&
        result.grokAccounts.length > 0
          ? { grokAccounts: result.grokAccounts }
          : {}),
      },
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
