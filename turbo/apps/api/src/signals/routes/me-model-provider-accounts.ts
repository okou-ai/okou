import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { personalModelProviderAccountsByIdContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { command } from "ccstate";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";

import { isNotFoundResponse, notFound } from "../../lib/error";
import { now } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely$ } from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  activateAccountRow$,
  isPublishedAccount,
  disconnectPersonalModelProviderAccounts$,
  connectedPersonalAccounts,
} from "../services/model-provider-account.service";
import { consumePersonalCodexRateLimitResetCredit$ } from "../services/model-provider-subscription-usage.service";
import {
  readPersonalSubscriptions$,
  supportsFullProviderSet,
} from "../services/personal-subscription-read";
import { subscriptionResponse } from "../services/subscription-usage-snapshot";
import { resetDisconnectedMemberModelSelection } from "../services/member-subscription-models.service";

const resetMemberModelSelection$ = resetDisconnectedMemberModelSelection(
  organizationAuthContext$,
);

const getSubscriptionInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(modelControlsContract.get));
    const result = await set(
      readPersonalSubscriptions$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        accountId: params.id,
      },
      signal,
    );
    const response = result.modelProviders[0];
    if (
      !response ||
      (!supportsFullProviderSet(auth.tokenType) &&
        !isPublishedAccount(response))
    ) {
      return notFound("Resource not found");
    }
    return { status: 200 as const, body: response };
  },
);

const selectInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, userId } = get(organizationAuthContext$);
  const { id } = get(
    pathParamsOf(personalModelProviderAccountsByIdContract.select),
  );
  const result = await set(
    activateAccountRow$,
    { orgId, userId, id },
    "settings",
    signal,
  );
  return "status" in result
    ? result
    : { status: 204 as const, body: undefined };
});

const activateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(modelControlsContract.activate));
  const result = await set(
    activateAccountRow$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      id: params.id,
    },
    supportsFullProviderSet(auth.tokenType) ? "cli" : "installed",
    signal,
  );
  signal.throwIfAborted();
  if ("status" in result) {
    return result;
  }
  return {
    status: 200 as const,
    body: subscriptionResponse(result.account, result.shared, now()),
  };
});

const deleteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(
    pathParamsOf(personalModelProviderAccountsByIdContract.delete),
  );
  const result = await set(
    disconnectPersonalModelProviderAccounts$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      selection: {
        kind: "account",
        id: params.id,
        access: auth.tokenType === "session" ? "session" : "published",
      },
    },
    signal,
  );
  signal.throwIfAborted();
  if (result) {
    return result;
  }
  await set(resetMemberModelSelection$);
  signal.throwIfAborted();
  await set(publishPersonalModelProvidersChangedSafely$, auth);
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
    .where(connectedPersonalAccounts(auth, params.id))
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
    route: modelControlsContract.get,
    handler: authRoute({ ...auth, agentAccess: true }, getSubscriptionInner$),
  },
  {
    route: personalModelProviderAccountsByIdContract.select,
    handler: authRoute({ ...auth, accept: ["session"] }, selectInner$),
  },
  {
    route: modelControlsContract.activate,
    handler: authRoute({ ...auth, agentAccess: true }, activateInner$),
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
