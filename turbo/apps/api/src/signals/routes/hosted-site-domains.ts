import { command, type Command, type Computed } from "ccstate";
import { settle } from "../utils";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import {
  HostedDomainError,
  addHostedSiteDomain$,
  hostedDomainProbe$,
  readHostedSiteDomains$,
  readHostedSiteDomainSetup$,
  removeHostedSiteDomain$,
  resolveHostedCustomDomain$,
  selectHostedSiteDomain$,
  verifyHostedSiteDomain$,
} from "../services/hosted-site-domains.service";
import type { RouteEntry } from "../route-entry";

async function ownerResponse<T>(operation: Promise<T>) {
  const result = await settle(operation);
  if (result.ok) {
    return { status: 200 as const, body: result.value };
  }
  const error = result.error;
  if (error instanceof HostedDomainError) {
    return {
      status: error.status,
      body: { error: { code: error.code, message: error.message } },
    };
  }
  throw error;
}
function ownerDomainHandler<TParams extends object, TResult>(
  params$: Computed<TParams>,
  service$: Command<
    Promise<TResult>,
    [{ readonly orgId: string; readonly userId: string } & TParams, AbortSignal]
  >,
) {
  return authRoute(
    ownerAuth,
    command(({ get, set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "private, no-store");
      return ownerResponse(
        set(
          service$,
          { ...get(organizationAuthContext$), ...get(params$) },
          signal,
        ),
      );
    }),
  );
}

function ownerDomainMutationHandler<
  TParams extends object,
  TBody extends object,
  TError,
  TResult,
>(
  params$: Computed<TParams>,
  body$: Computed<
    Promise<
      | { readonly ok: true; readonly data: TBody }
      | { readonly ok: false; readonly response: TError }
    >
  >,
  service$: Command<
    Promise<TResult>,
    [
      { readonly orgId: string; readonly userId: string } & TParams & TBody,
      AbortSignal,
    ]
  >,
) {
  return authRoute(
    ownerAuth,
    command(async ({ get, set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "private, no-store");
      const body = await get(body$);
      signal.throwIfAborted();
      if (!body.ok) {
        return body.response;
      }
      return ownerResponse(
        set(
          service$,
          { ...get(organizationAuthContext$), ...get(params$), ...body.data },
          signal,
        ),
      );
    }),
  );
}

const resolve$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return {
    status: 200 as const,
    body: await set(
      resolveHostedCustomDomain$,
      get(pathParamsOf(hostContract.resolveCustomDomain)).hostname,
      signal,
    ),
  };
});
const probe$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return {
    status: 200 as const,
    body: await set(
      hostedDomainProbe$,
      {
        ...get(pathParamsOf(hostContract.customDomainProbe)),
        ...get(queryOf(hostContract.customDomainProbe)),
      },
      signal,
    ),
  };
});
const ownerAuth = {
  requiredCapability: "host:write",
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;
export const hostedSiteDomainRoutes: readonly RouteEntry[] = [
  {
    route: hostContract.siteDomains,
    handler: ownerDomainHandler(
      pathParamsOf(hostContract.siteDomains),
      readHostedSiteDomains$,
    ),
  },
  {
    route: hostContract.siteDomainSetup,
    handler: ownerDomainHandler(
      pathParamsOf(hostContract.siteDomainSetup),
      readHostedSiteDomainSetup$,
    ),
  },
  {
    route: hostContract.addSiteDomain,
    handler: ownerDomainMutationHandler(
      pathParamsOf(hostContract.addSiteDomain),
      bodyResultOf(hostContract.addSiteDomain),
      addHostedSiteDomain$,
    ),
  },
  {
    route: hostContract.verifySiteDomain,
    handler: ownerDomainMutationHandler(
      pathParamsOf(hostContract.verifySiteDomain),
      bodyResultOf(hostContract.verifySiteDomain),
      verifyHostedSiteDomain$,
    ),
  },
  {
    route: hostContract.removeSiteDomain,
    handler: ownerDomainMutationHandler(
      pathParamsOf(hostContract.removeSiteDomain),
      bodyResultOf(hostContract.removeSiteDomain),
      removeHostedSiteDomain$,
    ),
  },
  {
    route: hostContract.selectSiteDomain,
    handler: ownerDomainMutationHandler(
      pathParamsOf(hostContract.selectSiteDomain),
      bodyResultOf(hostContract.selectSiteDomain),
      selectHostedSiteDomain$,
    ),
  },
  { route: hostContract.resolveCustomDomain, handler: resolve$ },
  { route: hostContract.customDomainProbe, handler: probe$ },
];
