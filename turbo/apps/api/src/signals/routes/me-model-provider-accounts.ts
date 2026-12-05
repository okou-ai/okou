import {
  personalModelProviderAccountsByIdContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { command, computed } from "ccstate";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { and, eq } from "drizzle-orm";

import { isNotFoundResponse, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import {
  activatePersonalModelProviderAccount$,
  disconnectPersonalModelProviderAccounts$,
  personalModelProviderAccountResponseById,
  personalSubscriptionAccountAccessCondition,
} from "../services/model-provider-account.service";
import {
  consumePersonalCodexRateLimitResetCredit$,
  refreshPersonalModelProviderSubscriptionUsage$,
} from "../services/model-provider-subscription-usage.service";
import { resetDisconnectedMemberModelSelection } from "../services/member-subscription-models.service";
import {
  subscriptionSwitchRecoveries,
  enqueueSubscriptionRecovery$,
} from "../services/subscription-switch-recovery.service";
import { waitUntil } from "../context/wait-until";
import { continueIntegrationRecovery$ } from "../services/integration-recovery-continuation.service";

const resetMemberModelSelection$ = resetDisconnectedMemberModelSelection(
  organizationAuthContext$,
);

function managedPersonalAccountCondition(args: {
  readonly id: string;
  readonly orgId: string;
  readonly userId: string;
}) {
  return and(
    eq(modelProviderAccounts.id, args.id),
    personalSubscriptionAccountAccessCondition(),
    eq(modelProviderAccounts.orgId, args.orgId),
    eq(modelProviderAccounts.userId, args.userId),
  );
}

const subscriptionResponse$ = personalModelProviderAccountResponseById(
  computed((get) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(personalSubscriptionsContract.get));
    return { orgId: auth.orgId, userId: auth.userId, id: params.id };
  }),
);

const getSubscriptionInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const provider = await get(subscriptionResponse$);
    signal.throwIfAborted();
    if (!provider) {
      return notFound("Resource not found");
    }
    const refreshed = await set(
      refreshPersonalModelProviderSubscriptionUsage$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        result: { modelProviders: [provider] },
        forceRefresh: true,
      },
      signal,
    );
    const response = refreshed.modelProviders[0];
    if (!response) {
      throw new Error("Subscription usage refresh returned no account");
    }
    return { status: 200 as const, body: response };
  },
);

const activateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(
    pathParamsOf(personalModelProviderAccountsByIdContract.activate),
  );
  const recoveries = await get(
    subscriptionSwitchRecoveries({ ...auth, id: params.id }),
  );
  signal.throwIfAborted();
  const result = await set(
    activatePersonalModelProviderAccount$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      id: params.id,
    },
    signal,
  );
  signal.throwIfAborted();
  if (!("status" in result)) {
    for (const recovery of recoveries) {
      const input = await set(
        enqueueSubscriptionRecovery$,
        { ...auth, recovery, account: result, change: "switch" },
        signal,
      );
      if (input) {
        waitUntil(set(continueIntegrationRecovery$, input, signal));
      }
    }
  }
  return "status" in result ? result : { status: 200 as const, body: result };
});

const deleteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const featureSwitchContext = await get(
    userFeatureSwitchContext(auth.orgId, auth.userId),
  );
  signal.throwIfAborted();
  const params = get(
    pathParamsOf(personalModelProviderAccountsByIdContract.delete),
  );
  const result = await set(
    disconnectPersonalModelProviderAccounts$,
    {
      featureSwitchContext,
      orgId: auth.orgId,
      userId: auth.userId,
      selection: { kind: "account", id: params.id },
    },
    signal,
  );
  signal.throwIfAborted();
  if (result) {
    return result;
  }
  await set(resetMemberModelSelection$);
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

const resetInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const route =
    personalModelProviderAccountsByIdContract.resetSubscriptionUsage;
  const params = get(pathParamsOf(route));
  const body = await get(bodyResultOf(route));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const [account] = await get(db$)
    .select()
    .from(modelProviderAccounts)
    .where(
      managedPersonalAccountCondition({
        orgId: auth.orgId,
        userId: auth.userId,
        id: params.id,
      }),
    )
    .limit(1);
  signal.throwIfAborted();
  if (!account || account.type !== "codex-oauth-token") {
    return notFound("Resource not found");
  }
  const result = await set(
    consumePersonalCodexRateLimitResetCredit$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      idempotencyKey: body.data.idempotencyKey,
      modelProviderAccountId: account.id,
    },
    signal,
  );
  signal.throwIfAborted();
  return isNotFoundResponse(result)
    ? result
    : { status: 200 as const, body: result };
});

const auth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

export const meModelProviderAccountRoutes: readonly RouteEntry[] = [
  {
    route: personalSubscriptionsContract.get,
    handler: authRoute(
      { ...auth, requiredCapability: "subscription:read" },
      getSubscriptionInner$,
    ),
  },
  {
    route: personalModelProviderAccountsByIdContract.activate,
    handler: authRoute(
      { ...auth, requiredCapability: "subscription:switch" },
      activateInner$,
    ),
  },
  {
    route: personalModelProviderAccountsByIdContract.delete,
    handler: authRoute(auth, deleteInner$),
  },
  {
    route: personalModelProviderAccountsByIdContract.resetSubscriptionUsage,
    handler: authRoute(auth, resetInner$),
  },
];
