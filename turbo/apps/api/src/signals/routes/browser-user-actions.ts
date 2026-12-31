import {
  browserUserActionsContract,
  BROWSER_USER_ACTION_MAX_APPLY_BODY_BYTES,
} from "@okouai/api-contracts/contracts/browser-user-actions";
import { command, type Command, type Computed } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { badRequestMessage } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import {
  bodyResultOf,
  pathParamsOf,
  type BodyResult,
} from "../context/request";
import type { RouteEntry } from "../route-entry";
import { browserErrorResponse as errorResponse } from "../services/browser-error";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import {
  applyBrowserUserAction$,
  prepareBrowserUserFileUpload$,
  cancelBrowserUserAction$,
  createBrowserUserAction$,
  preflightBrowserUserAction$,
  readBrowserUserAction$,
  type BrowserUserActionServiceError,
} from "../services/browser-user-actions.service";

const authOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;
const createAuthOptions = {
  ...authOptions,
  acceptAnySandboxCapability: true,
  accept: ["agent", "sandbox"],
} as const;

type ActionResult<T> =
  { readonly kind: "ok"; readonly value: T } | BrowserUserActionServiceError;

interface TokenActionOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly requestToken: string;
}

function respondAction<T, const S extends 200 | 201>(
  result: ActionResult<T>,
  status: S,
) {
  return result.kind === "error"
    ? errorResponse(result)
    : { status, body: result.value };
}

const createBody$ = bodyResultOf(browserUserActionsContract.create);
const createInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent" && auth.tokenType !== "sandbox") {
    return badRequestMessage("Browser user actions require a run token");
  }
  const body = await get(createBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  if (
    body.data.fields.some((field) => {
      return "backendNodeIds" in field;
    })
  ) {
    const features = await set(
      loadUserFeatureSwitchContext$,
      auth.orgId,
      auth.userId,
      signal,
    );
    if (!isFeatureEnabled(FeatureSwitchKey.BrowserInputTargets, features)) {
      return badRequestMessage("Grouped Browser inputs are disabled");
    }
  }
  return respondAction(
    await set(
      createBrowserUserAction$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        runId: auth.runId,
        input: body.data,
      },
      signal,
    ),
    201,
  );
});

function tokenRoute<
  R extends
    | typeof browserUserActionsContract.get
    | typeof browserUserActionsContract.preflight
    | typeof browserUserActionsContract.cancel,
  T,
>(
  route: R,
  action$: Command<Promise<ActionResult<T>>, [TokenActionOwner, AbortSignal]>,
  body$?: Computed<Promise<BodyResult<unknown>>>,
): RouteEntry {
  const params$ = pathParamsOf(route);
  return {
    route,
    handler: authRoute(
      authOptions,
      command(async ({ get, set }, signal: AbortSignal) => {
        const auth = get(organizationAuthContext$);
        if (body$) {
          const body = await get(body$);
          signal.throwIfAborted();
          if (!body.ok) {
            return body.response;
          }
        }
        return respondAction(
          await set(
            action$,
            {
              orgId: auth.orgId,
              userId: auth.userId,
              requestToken: get(params$).requestToken,
            },
            signal,
          ),
          200,
        );
      }),
    ),
  };
}

function tokenBodyRoute<
  R extends
    | typeof browserUserActionsContract.prepareFileUpload
    | typeof browserUserActionsContract.apply,
  Input,
  T,
>(
  route: R,
  body$: Computed<Promise<BodyResult<Input>>>,
  action$: Command<
    Promise<ActionResult<T>>,
    [TokenActionOwner & { readonly input: Input }, AbortSignal]
  >,
  requestBodyPolicy?: RouteEntry["requestBodyPolicy"],
): RouteEntry {
  const params$ = pathParamsOf(route);
  return {
    route,
    handler: authRoute(
      authOptions,
      command(async ({ get, set }, signal: AbortSignal) => {
        const auth = get(organizationAuthContext$);
        const body = await get(body$);
        signal.throwIfAborted();
        if (!body.ok) {
          return body.response;
        }
        return respondAction(
          await set(
            action$,
            {
              orgId: auth.orgId,
              userId: auth.userId,
              requestToken: get(params$).requestToken,
              input: body.data,
            },
            signal,
          ),
          200,
        );
      }),
    ),
    ...(requestBodyPolicy ? { requestBodyPolicy } : {}),
  };
}

export const browserUserActionRoutes: readonly RouteEntry[] = [
  {
    route: browserUserActionsContract.create,
    handler: authRoute(createAuthOptions, createInner$),
  },
  tokenRoute(browserUserActionsContract.get, readBrowserUserAction$),
  tokenRoute(
    browserUserActionsContract.preflight,
    preflightBrowserUserAction$,
    bodyResultOf(browserUserActionsContract.preflight),
  ),
  tokenBodyRoute(
    browserUserActionsContract.prepareFileUpload,
    bodyResultOf(browserUserActionsContract.prepareFileUpload),
    prepareBrowserUserFileUpload$,
  ),
  tokenBodyRoute(
    browserUserActionsContract.apply,
    bodyResultOf(browserUserActionsContract.apply),
    applyBrowserUserAction$,
    {
      maxBytes: BROWSER_USER_ACTION_MAX_APPLY_BODY_BYTES,
      tooLargeMessage: "Browser input request is too large",
    },
  ),
  tokenRoute(
    browserUserActionsContract.cancel,
    cancelBrowserUserAction$,
    bodyResultOf(browserUserActionsContract.cancel),
  ),
];
