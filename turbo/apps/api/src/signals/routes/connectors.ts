import { bindConnectionAction$ } from "../services/chat-action-binding";
import { completeConnectionAction$ } from "../services/chat-action-connection";
import {
  workspaceMcpService,
  workspaceMcpOnly,
} from "../services/google-workspace-access";
import { confirmConnectorAuthorization$ } from "../services/connector-oauth-confirmation.service";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  boundBrowserAuthorization,
  prepareConnectorBinding$,
  setConnectorProofCookie$,
} from "../services/connector-oauth-binding.service";
import {
  connectedSkillBundle,
  connectedSkillSlugs,
} from "../services/connector-skill.service";
import { contentBundleKey } from "@okouai/core/content-bundle";
import { customSearchCandidates } from "../services/connector-search";
import { signPresignedGetUrl$ } from "../external/s3";
import type { infer as zInfer } from "zod";
import { command, computed, type Computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  connectorOauthStartIosTransforms,
  connectorOpenIdStartIosTransforms,
} from "@okouai/api-contracts/client-transforms/connector-oauth-start";
import {
  builtinConnectorManualGrantContract,
  builtinConnectorNoAuthGrantContract,
  builtinConnectorOpenIdStartContract,
  builtinConnectorOauthStartContract,
  builtinConnectorsMainContract,
  builtinConnectorsSearchContract,
  connectorSkillContract,
} from "@okouai/api-contracts/contracts/connectors";
import type { PublicConnectorCatalogDetail } from "@okouai/api-contracts/contracts/connector-catalog";
import { connectorGrantScopes } from "@okouai/connectors/connector-auth-method";
import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  isGoogleUserConnector,
  oauthRequestMethod,
} from "../services/connector-oauth-request.service";
import { connectors } from "@okouai/db/runtime/connector";
import { insertConnectorOAuthState$ } from "../services/connector-oauth-state.service";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import {
  badRequestMessage,
  conflict,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { env } from "../../lib/env";
import { db$ } from "../external/db";
import { logger } from "../../lib/log";
import {
  connectManualGrantBuiltinConnector$,
  connectNoAuthBuiltinConnector$,
  builtinConnectorList,
  builtinConnectorSearch$,
} from "../services/connector-data.service";
import {
  readConnectorResolver$,
  type ConnectorActionMethodResolution,
  type ResolvedConnectorActionMethod,
} from "../services/connector-action-resolver.service";
import { isConnectorCatalogUnavailableError } from "../services/connector-catalog-reader.service";
import type { RouteEntry } from "../route-entry";
import { settle } from "../utils";
import {
  getBuiltinConnectorOAuthCallbackUrlForMethod,
  getBuiltinConnectorOpenIdCallbackOriginForMethod,
} from "./connector-oauth-origin";
import {
  builtinOAuthFamilyByGrant,
  type BuiltinGrantKind,
  connectorOAuthAccountIds,
  connectorOAuthStateExpiresAt,
} from "../../lib/connector-oauth-state";
import { connectorNativeAppAuthorization } from "./connector-native-app-authorization";
import {
  connectorStartUrl$,
  connectorHttpsCallbackUrl,
  connectorHttpsReturnState,
} from "../services/connector-native-return";
import {
  buildBuiltinConnectorAuthCodeAuthUrlWithMethod,
  type BuiltinAuthorizationMethod,
  prepareBuiltinConnectorAuthCodeStartWithMethod,
} from "./connector-auth-code-start";
import {
  buildBuiltinConnectorOpenIdAuthUrlWithMethod,
  prepareBuiltinConnectorOpenIdAuthStartWithMethod,
} from "./connector-openid-auth-start";

const connectorReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

const connectorWriteAuth = {
  reverify: "connectorAuthorization",
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

function connectorUnavailable(connectorSlug: string) {
  return {
    status: 403 as const,
    body: {
      error: {
        message: `${connectorSlug} connector is not available`,
        code: "FORBIDDEN",
      },
    },
  };
}

function internalServerError(message: string) {
  return {
    status: 500 as const,
    body: {
      error: {
        message,
        code: "INTERNAL_SERVER_ERROR",
      },
    },
  };
}

function requestedScopeSnapshot(
  grant: Parameters<typeof connectorGrantScopes>[0],
): string {
  return JSON.stringify(connectorGrantScopes(grant));
}

function connectorAccountMutationFailureResponse(
  kind:
    | "missing"
    | "ambiguous"
    | "sibling-disabled"
    | "accountNotFound"
    | "accountAmbiguous"
    | "siblingDisabled",
) {
  if (kind === "missing" || kind === "accountNotFound") {
    return notFound("Connector account not found");
  }
  if (kind === "ambiguous" || kind === "accountAmbiguous") {
    return conflict("Multiple connector accounts require an exact choice");
  }
  return conflict("This connector does not support additional accounts");
}

type ActionGrantKind =
  PublicConnectorCatalogDetail["authMethods"][number]["grantKind"];

function connectorMethodResolutionError(
  resolution: Exclude<ConnectorActionMethodResolution, { readonly ok: true }>,
  args: {
    readonly connectorSlug: string;
    readonly authMethodId: string;
    readonly expectedGrantKind: ActionGrantKind;
    readonly expectedGrantLabel: string;
    readonly missingGrantWhenAbsent?: boolean;
  },
) {
  switch (resolution.reason) {
    case "unknown_connector": {
      return badRequestMessage(
        `${args.connectorSlug} connector is not supported`,
      );
    }
    case "unknown_auth_method":
    case "wrong_grant_kind": {
      if (
        args.missingGrantWhenAbsent &&
        !resolution.catalogConnector.authMethods.some((method) => {
          return method.grantKind === args.expectedGrantKind;
        })
      ) {
        return badRequestMessage(
          `${args.connectorSlug} connector does not use ${args.expectedGrantLabel}`,
        );
      }
      if (resolution.reason === "unknown_auth_method") {
        return badRequestMessage(
          `${args.connectorSlug} connector does not have ${args.authMethodId} auth method`,
        );
      }
      return badRequestMessage(
        `${args.connectorSlug} ${args.authMethodId} auth method does not use ${args.expectedGrantLabel}`,
      );
    }
    case "hidden_auth_method":
    case "missing_executable_capability": {
      return connectorUnavailable(args.connectorSlug);
    }
  }
}

const getBuiltinConnectorListInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const result = await get(
    builtinConnectorList({ orgId: auth.orgId, userId: auth.userId }),
  );
  return { status: 200 as const, body: result };
});

const skillBundle$ = connectedSkillBundle(
  organizationAuthContext$,
  queryOf(connectorSkillContract.download),
);
const skillSlugs$ = connectedSkillSlugs(organizationAuthContext$);

const downloadConnectorSkill$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const bundle = await get(skillBundle$);
    signal.throwIfAborted();
    if (!bundle) {
      return notFound(
        "Skill unavailable. Check your connections with okou connector search.",
      );
    }
    const downloadUrl = await set(signPresignedGetUrl$, {
      bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
      key: contentBundleKey(bundle.sha256),
      publicEndpoint: true,
      expiresInSeconds: 60,
      responseCacheControl: "private, no-store",
    });
    signal.throwIfAborted();
    return { status: 200 as const, body: { ...bundle, downloadUrl } };
  },
);

const customCandidates$ = customSearchCandidates(organizationAuthContext$);
const connectorFeatures$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);
const searchBuiltinConnectorsInner$ = command(async ({ get, set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const query = get(queryOf(builtinConnectorsSearchContract.search));
  const features = await get(connectorFeatures$);
  const [custom, skillSlugs] = await Promise.all([
    query.includeCustom ? get(customCandidates$) : [],
    get(skillSlugs$),
  ]);
  const connectors = await settle(
    set(builtinConnectorSearch$, {
      features,
      keyword: query.keyword,
      limit: query.limit,
      custom,
      skillSlugs,
    }),
  );
  if (!connectors.ok) {
    if (isConnectorCatalogUnavailableError(connectors.error)) {
      return providerUnavailable(
        "Connector catalog is temporarily unavailable",
      );
    }
    throw connectors.error;
  }
  return {
    status: 200 as const,
    body: connectors.value,
  };
});

const connectManualGrantBuiltinConnectorInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(
      pathParamsOf(builtinConnectorManualGrantContract.connect),
    );
    const bodyResult = await get(
      bodyResultOf(builtinConnectorManualGrantContract.connect),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const resolver = await set(readConnectorResolver$, [params.connectorSlug]);
    signal.throwIfAborted();
    const resolved = await resolver.resolveNewActionMethod({
      connectorSlug: params.connectorSlug,
      authMethodId: bodyResult.data.authMethod,
      expectedGrantKind: "manual",
    });
    signal.throwIfAborted();
    if (!resolved.ok) {
      return connectorMethodResolutionError(resolved, {
        connectorSlug: params.connectorSlug,
        authMethodId: bodyResult.data.authMethod,
        expectedGrantKind: "manual",
        expectedGrantLabel: "a manual grant",
      });
    }

    const result = await set(
      connectManualGrantBuiltinConnector$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        runtimeMethod: resolved.runtimeMethod,
        snapshot: resolved.snapshot,
        values: bodyResult.data.values,
        account: bodyResult.data.account,
      },
      signal,
    );
    signal.throwIfAborted();

    if (result.status === "invalid") {
      return badRequestMessage(result.message);
    }
    if (result.status !== "connected") {
      return connectorAccountMutationFailureResponse(result.status);
    }

    const attemptId = crypto.randomUUID();
    const bound = await set(
      bindConnectionAction$,
      {
        ...auth,
        connectorSlug: params.connectorSlug,
        accountMutation: bodyResult.data.account,
      },
      attemptId,
      signal,
    );
    signal.throwIfAborted();
    if (bound) {
      await set(
        completeConnectionAction$,
        { ...auth, attemptId, connectionId: result.connector.id },
        signal,
      );
    }
    return {
      status: 200 as const,
      body: { connectionId: result.connector.id },
    };
  },
);

const connectNoAuthBuiltinConnectorInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(
      pathParamsOf(builtinConnectorNoAuthGrantContract.connect),
    );
    const bodyResult = await get(
      bodyResultOf(builtinConnectorNoAuthGrantContract.connect),
    );
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const resolver = await set(readConnectorResolver$, [params.connectorSlug]);
    signal.throwIfAborted();
    const resolved = await resolver.resolveNewActionMethod({
      connectorSlug: params.connectorSlug,
      authMethodId: bodyResult.data.authMethod,
      expectedGrantKind: "none",
    });
    signal.throwIfAborted();
    if (!resolved.ok) {
      return connectorMethodResolutionError(resolved, {
        connectorSlug: params.connectorSlug,
        authMethodId: bodyResult.data.authMethod,
        expectedGrantKind: "none",
        expectedGrantLabel: "a no-auth grant",
      });
    }

    const result = await set(
      connectNoAuthBuiltinConnector$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        runtimeMethod: resolved.runtimeMethod,
        snapshot: resolved.snapshot,
        account: bodyResult.data.account,
      },
      signal,
    );
    signal.throwIfAborted();

    if (result.status !== "connected") {
      return connectorAccountMutationFailureResponse(result.status);
    }

    const attemptId = crypto.randomUUID();
    const bound = await set(
      bindConnectionAction$,
      {
        ...auth,
        connectorSlug: params.connectorSlug,
        accountMutation: bodyResult.data.account,
      },
      attemptId,
      signal,
    );
    signal.throwIfAborted();
    if (bound) {
      await set(
        completeConnectionAction$,
        { ...auth, attemptId, connectionId: result.connector.id },
        signal,
      );
    }
    return {
      status: 200 as const,
      body: { connectionId: result.connector.id },
    };
  },
);

const accountMutationLog = logger("api:connector-account-mutation");

// The pinned iOS release launches supported native apps whenever their
// metadata is present. Select browser parameters before building the URL.
function confirmationRequest(
  body: zInfer<typeof builtinConnectorOauthStartContract.start.body>,
) {
  return {
    ...body,
    nativeAppAuthorization: undefined,
    nativeAppClientId: undefined,
  };
}

async function prepareAuthorization(
  request: Request,
  resolved: BuiltinAuthorizationMethod,
  body: zInfer<typeof builtinConnectorOauthStartContract.start.body>,
  expectedGrantKind: BuiltinGrantKind,
  signal: AbortSignal,
) {
  const { method } = resolved;
  if (method.grant.kind !== expectedGrantKind) {
    return internalServerError("Connector execution is not configured");
  }
  if (method.grant.kind === "openid-auth") {
    const prepared = prepareBuiltinConnectorOpenIdAuthStartWithMethod({
      connectorSlug: resolved.connectorSlug,
      method: resolved.method,
      nativeCallback: body.nativeCallback,
      origin: getBuiltinConnectorOpenIdCallbackOriginForMethod({
        request,
        method: resolved.method,
      }),
    });
    const authResult = await buildBuiltinConnectorOpenIdAuthUrlWithMethod({
      connectorSlug: resolved.connectorSlug,
      authMethodId: resolved.authMethodId,
      method: resolved.method,
      returnTo: prepared.returnTo,
      realm: prepared.realm,
      state: prepared.state,
    });
    signal.throwIfAborted();

    return {
      url: authResult.url,
      nativeAppAuthorization: undefined,
      platform: undefined,
      stored: {
        state: prepared.state,
        redirectUri: prepared.returnTo,
        authorizationUrl: authResult.url,
        codeVerifier: authResult.codeVerifier,
        oauthContext: JSON.stringify({ realm: prepared.realm }),
      },
    };
  }
  const redirectUri = getBuiltinConnectorOAuthCallbackUrlForMethod({
    request: request,
    method,
    connectorSlug: resolved.connectorSlug,
    callbackTarget: body.callbackTarget,
  });
  const prepared = prepareBuiltinConnectorAuthCodeStartWithMethod({
    resolved,
    redirectUri,
  });
  if (!prepared.ok) {
    if (
      isGoogleUserConnector(resolved.connectorSlug) &&
      prepared.reason === "auth_client_not_configured"
    ) {
      return connectorUnavailable(resolved.connectorSlug);
    }
    return internalServerError(
      `${resolved.connectorSlug} auth client not configured`,
    );
  }
  const state = connectorHttpsReturnState({
    state: prepared.state,
    nativeCallback: body.nativeCallback,
  });
  const authorization = await buildBuiltinConnectorAuthCodeAuthUrlWithMethod({
    connectorSlug: resolved.connectorSlug,
    authMethodId: resolved.authMethodId,
    method,
    authClient: prepared.authClient,
    redirectUri: prepared.redirectUri,
    state,
  });
  signal.throwIfAborted();
  const authResult = connectorNativeAppAuthorization({
    authorization,
    platform: body.nativeAppAuthorization,
    callbackTarget: body.callbackTarget,
    connectorSlug: resolved.connectorSlug,
    authMethodId: resolved.authMethodId,
    nativeAppClientId: body.nativeAppClientId,
  });

  const browser = !authResult.nativeAppAuthorization
    ? boundBrowserAuthorization(authResult)
    : authResult;
  return {
    url: browser.url,
    nativeAppAuthorization: authResult.nativeAppAuthorization,
    platform: body.nativeAppAuthorization,
    stored: {
      state: authResult.state ?? state,
      redirectUri: authResult.redirectUri ?? prepared.redirectUri,
      authorizationUrl: browser.url,
      oauthClientId: prepared.oauthClientId,
      codeVerifier: browser.codeVerifier,
      oauthContext: authResult.oauthContext,
    },
  };
}

const checkStartAccount$ = command(
  async (
    { get },
    connectorSlug: ResolvedConnectorActionMethod["connectorSlug"],
    account: zInfer<
      typeof builtinConnectorOauthStartContract.start.body
    >["account"],
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    // Reconnect selects the exact account. Add only reports sibling cardinality.
    const selected = await get(db$)
      .select({ id: connectors.id })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, auth.orgId),
          eq(connectors.userId, auth.userId),
          eq(connectors.connectorSlug, connectorSlug),
          account.intent === "reconnect"
            ? eq(connectors.id, account.connectionId)
            : undefined,
        ),
      )
      .limit(2);
    signal.throwIfAborted();
    const missing = account.intent === "reconnect" && selected.length === 0;
    accountMutationLog.debug("Resolved connector account mutation", {
      targetKind: "builtin",
      intent: account.intent,
      selectionCardinality:
        selected.length === 0
          ? "zero"
          : selected.length === 1
            ? "one"
            : "multiple",
      outcome: missing
        ? "missing"
        : account.intent === "add"
          ? "insert"
          : "update",
    });
    return !missing;
  },
);

function authorizationPolicy(
  params$: Computed<{ readonly connectorSlug: string }>,
) {
  return computed(async (get) => {
    const { connectorSlug } = get(params$);
    const workspace = workspaceMcpService(connectorSlug);
    const gmail = isGmailConnector(connectorSlug);
    if (!workspace && !gmail && !isGoogleUserConnector(connectorSlug)) {
      return { features: undefined, requestFilters: false };
    }
    const features = await get(connectorFeatures$);
    if (workspace && !workspaceMcpOnly(features, connectorSlug)) {
      return badRequestMessage(
        `${workspace.label} is unavailable for this account`,
      );
    }
    return {
      features,
      requestFilters:
        gmail && isFeatureEnabled(FeatureSwitchKey.GmailFilterScope, features),
    };
  });
}

function startBuiltinConnectorAuthorization(
  expectedGrantKind: BuiltinGrantKind,
) {
  const route =
    expectedGrantKind === "auth-code"
      ? builtinConnectorOauthStartContract.start
      : builtinConnectorOpenIdStartContract.start;
  const params$ = pathParamsOf(route);
  const policy$ = authorizationPolicy(params$);
  const body$ = bodyResultOf(route);
  return command(async ({ get, set }, signal: AbortSignal) => {
    const { connectorSlug } = get(params$);
    const bodyResult = await get(body$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const policy = await get(policy$);
    signal.throwIfAborted();
    if ("status" in policy) {
      return policy;
    }
    const auth = get(organizationAuthContext$);
    const resolver = await set(readConnectorResolver$, [connectorSlug]);
    signal.throwIfAborted();
    const { authMethod, account, completion } = bodyResult.data;
    const selection = {
      connectorSlug,
      authMethodId: authMethod,
      expectedGrantKind,
    };
    const resolved = await resolver.resolveNewActionMethod(selection);
    signal.throwIfAborted();
    if (!resolved.ok) {
      return connectorMethodResolutionError(resolved, {
        ...selection,
        expectedGrantLabel:
          expectedGrantKind === "auth-code"
            ? "an auth-code grant"
            : "an OpenID auth grant",
        missingGrantWhenAbsent: true,
      });
    }
    const family = builtinOAuthFamilyByGrant[expectedGrantKind];
    if (completion?.mode === "web" && completion.confirmationId) {
      return set(
        confirmConnectorAuthorization$,
        {
          id: completion.confirmationId,
          family,
          authMethod: resolved.authMethodId,
          target: { slug: connectorSlug },
          account,
        },
        signal,
      );
    }
    const { features, requestFilters } = policy;
    const method = oauthRequestMethod(resolved.runtimeMethod, requestFilters);
    const attempt = await prepareAuthorization(
      get(request$).raw,
      { connectorSlug, authMethodId: resolved.authMethodId, method, features },
      completion ? bodyResult.data : confirmationRequest(bodyResult.data),
      expectedGrantKind,
      signal,
    );
    signal.throwIfAborted();
    if ("status" in attempt) {
      return attempt;
    }
    const binding = set(prepareConnectorBinding$, {
      completion,
      family,
      nativeCallback: bodyResult.data.nativeCallback,
      provider: attempt.nativeAppAuthorization?.provider,
      platform: attempt.platform,
    });
    if (!binding.ok) {
      return binding.response;
    }
    const available = await set(
      checkStartAccount$,
      connectorSlug,
      account,
      signal,
    );
    signal.throwIfAborted();
    if (!available) {
      return connectorAccountMutationFailureResponse("missing");
    }
    const completionBinding = binding.binding;
    const { url, stored } = attempt;
    const attemptId = await set(
      insertConnectorOAuthState$,
      {
        ...stored,
        completionBinding,
        connectorSlug: resolved.connectorSlug,
        authMethod: resolved.authMethodId,
        userId: auth.userId,
        orgId: auth.orgId,
        oauthRequestedScopes: requestedScopeSnapshot(method.grant),
        accountMutation: account,
        expiresAt: connectorOAuthStateExpiresAt(completionBinding),
      },
      signal,
    );
    set(setConnectorProofCookie$, attemptId, binding.cookie);
    return {
      status: 200 as const,
      body: {
        authorizationUrl: await set(
          connectorStartUrl$,
          attemptId,
          url,
          completionBinding,
        ),
        nativeCallbackUrl: connectorHttpsCallbackUrl(stored.state, attemptId),
        nativeAppAuthorization: attempt.nativeAppAuthorization,
        connectionId: connectorOAuthAccountIds(family, account, attemptId)
          .reservedId,
        oauthAttemptId: attemptId,
      },
    };
  });
}
const startBuiltinConnectorOauthInner$ =
  startBuiltinConnectorAuthorization("auth-code");
const startBuiltinConnectorOpenIdInner$ =
  startBuiltinConnectorAuthorization("openid-auth");

export const builtinConnectorsRoutes: readonly RouteEntry[] = [
  {
    route: builtinConnectorManualGrantContract.connect,
    handler: authRoute(
      connectorWriteAuth,
      connectManualGrantBuiltinConnectorInner$,
    ),
  },
  {
    route: builtinConnectorNoAuthGrantContract.connect,
    handler: authRoute(connectorWriteAuth, connectNoAuthBuiltinConnectorInner$),
  },
  {
    route: connectorSkillContract.download,
    handler: authRoute(connectorReadAuth, downloadConnectorSkill$),
  },
  {
    route: builtinConnectorsSearchContract.search,
    handler: authRoute(connectorReadAuth, searchBuiltinConnectorsInner$),
  },
  {
    route: builtinConnectorsMainContract.list,
    handler: authRoute(connectorReadAuth, getBuiltinConnectorListInner$),
  },
  {
    route: builtinConnectorOauthStartContract.start,
    handler: authRoute(connectorWriteAuth, startBuiltinConnectorOauthInner$),
    responseTransforms: connectorOauthStartIosTransforms,
  },
  {
    route: builtinConnectorOpenIdStartContract.start,
    handler: authRoute(connectorWriteAuth, startBuiltinConnectorOpenIdInner$),
    responseTransforms: connectorOpenIdStartIosTransforms,
  },
];
