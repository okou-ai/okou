import { command } from "ccstate";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { isPublishedAccount } from "../services/model-provider-account.service";
import {
  readPersonalSubscriptions$,
  supportsFullProviderSet,
} from "../services/personal-subscription-read";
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
  return { status: 200 as const, body: await set(listAccounts$, signal) };
});

const listSubscriptionsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { modelProviders } = await set(listAccounts$, signal);
    const { tokenType } = get(organizationAuthContext$);
    return {
      status: 200 as const,
      body: {
        subscriptions: supportsFullProviderSet(tokenType)
          ? modelProviders
          : modelProviders.filter(isPublishedAccount),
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
    route: modelControlsContract.subscriptions,
    handler: authRoute(
      { ...listAuthOptions, oauthScope: "okou:subscription:read" },
      listSubscriptionsInner$,
    ),
  },
];
