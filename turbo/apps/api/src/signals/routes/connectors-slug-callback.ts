import {
  boundConnectorRedirect$,
  type ConnectorProviderQuery,
} from "../services/connector-oauth-return.service";
import { requestIO } from "../context/request-io";
import { connectorSlugCallbackIosTransforms } from "@okouai/api-contracts/client-transforms/connector-slug-callback";
import {
  connectorCallbackResultUrl,
  connectorNativeDirectCallbackUrl,
} from "../services/connector-native-return";
import { publishGetStartedTaskRefresh$ } from "../services/get-started-task-facts.service";
import { command } from "ccstate";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import {
  builtinConnectorsSlugCallbackContract,
  type ConnectorOauthCallbackResult,
} from "@okouai/api-contracts/contracts/connectors-slug-callback";
import {
  connectorAuthMethodIdSchema,
  type ConnectorSlug,
} from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectorGrantScopes,
  resolveConnectorAuthClient,
} from "@okouai/connectors/connector-auth-method";
import {
  exchangeConnectorAuthCodeWithMethod,
  parseConnectorAuthCodeCallback,
  parseConnectorOpenIdCallback,
  verifyConnectorOpenIdAuthCallbackWithMethod,
  type ConnectorAuthProviderGrantResult,
} from "@okouai/connectors/auth-providers";
import { oauthFailureDiagnostics } from "@okouai/connectors/auth-providers/oauth/error";

import { setResHeader$ } from "../context/hono";
import { pathParamsOf, queryOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { publishMemberSignal$ } from "../external/realtime";
import { connectorOAuthSettings } from "../../lib/connector-oauth-settings";
import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import {
  claimBuiltinConnectorOAuthState$,
  getConnectorOAuthStateStatus$,
  type StoredBuiltinOAuthState,
} from "../services/connector-oauth-state.service";
import { recordConnectorOAuthCompletion$ } from "../services/connector-oauth-completion.service";
import { publishBuiltinConnectorInvalidationAfterCommit$ } from "../services/connector-client-invalidation.service";
import {
  connectorActionResolverForSnapshot,
  type ConnectorActionResolver,
  type ResolvedConnectorActionMethod,
} from "../services/connector-action-resolver.service";
import {
  getConnectorRuntimeConnector,
  type ConnectorRuntimeSelection,
} from "../services/connector-catalog-runtime.service";
import { currentCatalogSchema } from "../services/connector-catalog-columns";
import {
  connectorRuntimeSlugSelectionReadPlan,
  connectorRuntimeSlugSelectionFromRows,
} from "../services/connector-catalog-slug-source.service";
import {
  connectorConnectionWriteFailureMessage,
  upsertBuiltinConnectorTokenConnection$,
} from "../services/connector-data.service";
import { resolveOAuthRequestedScopeSnapshot } from "../services/connector-oauth-scope-snapshot.service";
import {
  linkGithubUser$,
  loadActiveGithubInstallationForOrg$,
} from "../services/github-oauth.service";
import { safeJsonParse, safeSync, tapError } from "../utils";
import { SLACK_CONNECTOR_OAUTH_STATE_PREFIX } from "../services/slack-connector-oauth-state";
import type { RouteEntry } from "../route-entry";
import {
  builtinOAuthFamilyByGrant,
  type BuiltinGrantKind,
  clearConnectorOAuthCookies,
  connectorOAuthAccountIds,
  connectorOAuthRedirectResponse,
} from "../../lib/connector-oauth-state";
import { openIdRealmForOrigin } from "./connector-openid-auth-start";
import {
  isAndroidGoogleAuthorization,
  isStravaMobileAuthorization,
  nativeConnectorCallbackResponse,
  nativeConnectorReturn,
} from "./connector-native-app-authorization";

const L = logger("connectors:oauth-callback");
const GOOGLE_OIDC_SCOPE_ALIASES: Readonly<Record<string, string>> =
  Object.freeze({
    email: "https://www.googleapis.com/auth/userinfo.email",
    profile: "https://www.googleapis.com/auth/userinfo.profile",
  });
type CallbackIdentity = {
  readonly userId: string;
  readonly orgId: string;
};

type OAuthCallbackDiagnostics = {
  stage:
    | "exchange_and_profile"
    | "persist_connection"
    | "link_github_integration"
    | "record_completion"
    | "publish_invalidation"
    | "redirect";
};

type CallbackBaseState = {
  readonly identity: CallbackIdentity;
  readonly oauthRequestedScopes: readonly string[];
  readonly resolvedMethod: ResolvedConnectorActionMethod;
  readonly account: ConnectorAccountMutationIntent;
  readonly insertConnectionId?: string;
};

function redirectWithError(
  origin: string,
  connectorSlug: string,
  message: string,
  clearCookies = false,
): Response {
  const errorUrl = new URL("/connector/error", origin);
  errorUrl.searchParams.set("connectorSlug", connectorSlug);
  errorUrl.searchParams.set("message", message);

  const response = connectorOAuthRedirectResponse(errorUrl.toString());
  if (clearCookies) {
    clearConnectorOAuthCookies(response);
  }
  return response;
}

function invalidStateRedirectResponse(
  origin: string,
  connectorSlug: string,
): Response {
  return redirectWithError(
    origin,
    connectorSlug,
    "Invalid state - please try again",
    true,
  );
}

function canonicalGoogleScope(scope: string): string {
  return GOOGLE_OIDC_SCOPE_ALIASES[scope] ?? scope;
}

function hasAllRequestedGoogleScopes(
  requestedScopes: readonly string[],
  grantedScopes: readonly string[],
): boolean {
  const granted = new Set(grantedScopes.map(canonicalGoogleScope));
  return requestedScopes.every((scope) => {
    return granted.has(canonicalGoogleScope(scope));
  });
}

function hasRequiredAndroidGoogleGrant(
  requestedScopes: readonly string[],
  grantedScopes: readonly string[],
  token: ConnectorAuthProviderGrantResult,
): boolean {
  return (
    hasAllRequestedGoogleScopes(requestedScopes, grantedScopes) &&
    Boolean(token.outputs.refreshToken) &&
    Boolean(token.userInfo?.id)
  );
}

function appCallbackOrigin(): string {
  return new URL(env("APP_URL")).origin;
}

async function exchangeTokenForConnector(args: {
  readonly resolvedMethod: ResolvedConnectorActionMethod;
  readonly authorizationUrl: string | null;
  readonly code: string;
  readonly redirectUri: string;
  readonly state: string | undefined;
  readonly codeVerifier: string | undefined;
  readonly oauthContext: ReturnType<typeof parseConnectorAuthCodeCallback>;
}): Promise<ConnectorAuthProviderGrantResult> {
  if (
    args.resolvedMethod.method.grant.kind !== "auth-code" ||
    args.resolvedMethod.method.client === undefined
  ) {
    throw new Error("Connector execution is not configured");
  }
  const authClient = resolveConnectorAuthClient(
    args.resolvedMethod.method.client,
    optionalEnv,
  );
  if (!authClient) {
    throw new Error(
      `${args.resolvedMethod.connectorSlug} auth client not configured`,
    );
  }

  return await exchangeConnectorAuthCodeWithMethod({
    oauthSettings: connectorOAuthSettings(),
    connectorSlug: args.resolvedMethod.connectorSlug,
    authMethodId: args.resolvedMethod.authMethodId,
    method: args.resolvedMethod.method,
    authClient,
    authorizationUrl: args.authorizationUrl,
    code: args.code,
    redirectUri: args.redirectUri,
    state: args.state,
    codeVerifier: args.codeVerifier,
    oauthContext: args.oauthContext,
  });
}

function resolveConnectorWithGrant(args: {
  readonly snapshot: ConnectorRuntimeSelection;
  readonly connectorSlug: ConnectorSlug;
  readonly grantKind: BuiltinGrantKind;
  readonly origin: string;
}): Response | null {
  const connector = getConnectorRuntimeConnector(
    args.snapshot,
    args.connectorSlug,
  );
  if (!connector) {
    return redirectWithError(
      args.origin,
      args.connectorSlug,
      "Unknown connector slug",
    );
  }
  if (
    ![...connector.methods.values()].some((runtimeMethod) => {
      return runtimeMethod.method.grant.kind === args.grantKind;
    })
  ) {
    const label = args.grantKind === "auth-code" ? "auth-code" : "OpenID auth";
    return redirectWithError(
      args.origin,
      args.connectorSlug,
      `${args.connectorSlug} connector does not use an ${label} grant`,
    );
  }
  return null;
}

const claimStoredOAuthStateForCallback$ = command(
  async (
    { set },
    args: {
      readonly state: string;
      readonly connectorSlug: ConnectorSlug;
      readonly origin: string;
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly ok: true; readonly storedState: StoredBuiltinOAuthState }
    | { readonly ok: false; readonly response: Response }
  > => {
    const storedStateResolution = await set(
      claimBuiltinConnectorOAuthState$,
      { state: args.state, connectorSlug: args.connectorSlug },
      signal,
    );
    if (storedStateResolution.kind !== "usable") {
      return {
        ok: false,
        response: invalidStateRedirectResponse(args.origin, args.connectorSlug),
      };
    }
    return { ok: true, storedState: storedStateResolution.state };
  },
);

function resolveStoredCallbackState(args: {
  readonly origin: string;
  readonly connectorSlug: ConnectorSlug;
  readonly storedState: StoredBuiltinOAuthState;
  readonly resolver: ConnectorActionResolver;
  readonly expectedGrantKind: BuiltinGrantKind;
}):
  | ({ readonly ok: true } & CallbackBaseState)
  | { readonly ok: false; readonly response: Response } {
  const authMethodResult = connectorAuthMethodIdSchema.safeParse(
    args.storedState.authMethod,
  );
  const resolvedMethod = authMethodResult.success
    ? args.resolver.resolveMethod({
        connectorSlug: args.connectorSlug,
        authMethodId: authMethodResult.data,
        expectedGrantKind: args.expectedGrantKind,
      })
    : null;
  if (!resolvedMethod?.ok) {
    return {
      ok: false,
      response: redirectWithError(
        args.origin,
        args.connectorSlug,
        "Invalid connector auth method - please try again",
        true,
      ),
    };
  }
  return {
    ok: true,
    identity: {
      userId: args.storedState.userId,
      orgId: args.storedState.orgId,
    },
    resolvedMethod,
    oauthRequestedScopes: resolveOAuthRequestedScopeSnapshot(
      args.storedState.oauthRequestedScopes,
      connectorGrantScopes(resolvedMethod.method.grant),
    ),
    account: args.storedState.accountMutation,
    insertConnectionId: connectorOAuthAccountIds(
      builtinOAuthFamilyByGrant[args.expectedGrantKind],
      args.storedState.accountMutation,
      args.storedState.id,
    ).reservedId,
  };
}

const linkGithubIntegrationAfterConnectorConnect$ = command(
  async (
    { set },
    args: {
      readonly connectorSlug: ConnectorSlug;
      readonly identity: CallbackIdentity;
      readonly token: ConnectorAuthProviderGrantResult;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    set(writeDb$);
    if (args.connectorSlug !== "github") {
      return;
    }

    const installation = await set(
      loadActiveGithubInstallationForOrg$,
      {
        orgId: args.identity.orgId,
      },
      signal,
    );
    if (!installation) {
      return;
    }

    const githubUserId = await set(
      linkGithubUser$,
      {
        installRecordId: installation.id,
        userId: args.identity.userId,
        knownGithubUserId: args.token.userInfo?.id,
      },
      signal,
    );
    signal.throwIfAborted();

    if (githubUserId) {
      await set(publishMemberSignal$, args.identity, "github:changed");
      signal.throwIfAborted();
    }
  },
);

function successRedirectResponse(args: {
  readonly origin: string;
  readonly connectorSlug: ConnectorSlug;
  readonly username: string | null | undefined;
}): Response {
  const successUrl = new URL("/connector/success", args.origin);
  successUrl.searchParams.set("connectorSlug", args.connectorSlug);
  successUrl.searchParams.set("username", args.username ?? "");

  const response = connectorOAuthRedirectResponse(successUrl.toString());
  clearConnectorOAuthCookies(response);
  return response;
}

function callbackResultFromRedirect(
  response: Response,
): ConnectorOauthCallbackResult {
  const location = response.headers.get("location");
  if (!location) {
    throw new Error("Connector callback response is missing a redirect");
  }
  const url = new URL(location);
  if (url.pathname === "/connector/success") {
    return {
      status: "success",
      username: url.searchParams.get("username") || null,
      nativeAppReturn: nativeConnectorReturn(response),
    };
  }
  if (url.pathname === "/connector/error") {
    return {
      status: "error",
      nativeAppReturn: nativeConnectorReturn(response),
      message:
        url.searchParams.get("message") ||
        "OAuth authorization failed. Please try again.",
    };
  }
  throw new Error(`Unexpected connector callback redirect: ${location}`);
}

const persistAndFinishBuiltinCallback$ = command(
  async (
    { set },
    args: CallbackBaseState & {
      readonly oauthAttemptId: string;
      readonly origin: string;
      readonly connectorSlug: ConnectorSlug;
      readonly token: ConnectorAuthProviderGrantResult;
      readonly grantedScopes: readonly string[];
      readonly linkGithub: boolean;
      readonly diagnostics?: OAuthCallbackDiagnostics;
    },
    signal: AbortSignal,
  ): Promise<Response> => {
    if (args.diagnostics) {
      args.diagnostics.stage = "persist_connection";
    }
    const result = await set(
      upsertBuiltinConnectorTokenConnection$,
      {
        orgId: args.identity.orgId,
        userId: args.identity.userId,
        runtimeMethod: args.resolvedMethod.runtimeMethod,
        snapshot: args.resolvedMethod.snapshot,
        outputs: args.token.outputs,
        userInfo: args.token.userInfo,
        oauthRequestedScopes: args.oauthRequestedScopes,
        oauthGrantedScopes: args.grantedScopes,
        expiresIn: args.token.expiresIn,
        extraConnectorSecrets: args.token.extraConnectorSecrets,
        account: args.account,
        insertConnectionId: args.insertConnectionId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status !== "connected") {
      return redirectWithError(
        args.origin,
        args.connectorSlug,
        connectorConnectionWriteFailureMessage(result.status),
        true,
      );
    }
    if (result.getStartedTaskEventId) {
      requestIO().join(
        set(
          publishGetStartedTaskRefresh$,
          result.getStartedTaskEventId,
          signal,
        ),
      );
    }
    if (args.linkGithub) {
      if (args.diagnostics) {
        args.diagnostics.stage = "link_github_integration";
      }
      await set(
        linkGithubIntegrationAfterConnectorConnect$,
        {
          connectorSlug: args.resolvedMethod.connectorSlug,
          identity: args.identity,
          token: args.token,
        },
        signal,
      );
      signal.throwIfAborted();
    }
    if (args.diagnostics) {
      args.diagnostics.stage = "record_completion";
    }
    await set(
      recordConnectorOAuthCompletion$,
      {
        attemptId: args.oauthAttemptId,
        connectionId: result.connector.id,
        orgId: args.identity.orgId,
        userId: args.identity.userId,
      },
      signal,
    );
    if (args.diagnostics) {
      args.diagnostics.stage = "publish_invalidation";
    }
    await set(
      publishBuiltinConnectorInvalidationAfterCommit$,
      {
        orgId: args.identity.orgId,
        userId: args.identity.userId,
        connectorSlug: args.connectorSlug,
      },
      signal,
    );
    if (args.diagnostics) {
      args.diagnostics.stage = "redirect";
    }
    return successRedirectResponse({
      origin: args.origin,
      connectorSlug: args.connectorSlug,
      username: result.connector.externalUsername,
    });
  },
);

function storedOpenIdRealm(
  storedContext: string | null,
  expectedReturnTo: string,
): string {
  if (storedContext) {
    const parsed = safeJsonParse(storedContext);
    if (
      typeof parsed === "object" &&
      parsed !== null &&
      "realm" in parsed &&
      typeof parsed.realm === "string"
    ) {
      return parsed.realm;
    }
  }
  return openIdRealmForOrigin(new URL(expectedReturnTo).origin);
}

function hasOpenIdCallbackFields(query: ConnectorProviderQuery): boolean {
  return Object.keys(query).some((name) => {
    return name.startsWith("openid.");
  });
}

function parseBuiltinGrant(
  stored: StoredBuiltinOAuthState,
  grantKind: BuiltinGrantKind,
  query: ConnectorProviderQuery,
) {
  if (grantKind === "openid-auth") {
    return {
      grantKind,
      assertion: parseConnectorOpenIdCallback(
        stored.connectorSlug,
        stored.authMethod,
        {
          callbackParams: query,
          expectedReturnTo: stored.redirectUri,
          expectedRealm: storedOpenIdRealm(
            stored.oauthContext,
            stored.redirectUri,
          ),
        },
      ),
    } as const;
  }
  const code = query.code ?? query.auth_code;
  if (!code) {
    throw new Error("Missing authorization code");
  }
  return {
    grantKind,
    code,
    oauthContext: parseConnectorAuthCodeCallback(
      stored.connectorSlug,
      stored.authMethod,
      query,
    ),
    nativeGrantedScopes: isStravaMobileAuthorization(stored)
      ? (query.scope ?? "").split(/[ ,]+/u).filter(Boolean)
      : undefined,
  } as const;
}

type BuiltinGrant = ReturnType<typeof parseBuiltinGrant>;

export function parseBoundBuiltinReturn(
  stored: StoredBuiltinOAuthState,
  family: "builtin" | "openid",
  query: ConnectorProviderQuery,
) {
  if (family === "openid" && query["openid.mode"] === "cancel") {
    const returnTo = query["openid.return_to"];
    const realm = query["openid.realm"];
    if (
      (returnTo !== undefined && returnTo !== stored.redirectUri) ||
      (realm !== undefined &&
        realm !== storedOpenIdRealm(stored.oauthContext, stored.redirectUri))
    ) {
      return null;
    }
    return { kind: "cancelled" } as const;
  }
  if (query.error) {
    return { kind: "cancelled" } as const;
  }
  const grant = safeSync(() => {
    return parseBuiltinGrant(
      stored,
      family === "openid" ? "openid-auth" : "auth-code",
      query,
    );
  });
  if (
    "error" in grant ||
    (grant.ok.grantKind === "auth-code" &&
      grant.ok.nativeGrantedScopes?.length === 0)
  ) {
    return null;
  }
  return { kind: "builtin", stored, ...grant.ok } as const;
}

async function exchangeAndValidateCallbackGrant(
  args: {
    readonly connectorSlug: ConnectorSlug;
    readonly grant: BuiltinGrant;
    readonly origin: string;
    readonly stored: StoredBuiltinOAuthState;
    readonly resolvedState: CallbackBaseState;
  },
  signal: AbortSignal,
): Promise<
  | {
      readonly ok: true;
      readonly token: ConnectorAuthProviderGrantResult;
      readonly grantedScopes: readonly string[];
    }
  | { readonly ok: false; readonly response: Response }
> {
  const { stored, resolvedState, grant } = args;
  const token =
    grant.grantKind === "openid-auth"
      ? await verifyConnectorOpenIdAuthCallbackWithMethod(
          {
            connectorSlug: resolvedState.resolvedMethod.connectorSlug,
            authMethodId: resolvedState.resolvedMethod.authMethodId,
            method: resolvedState.resolvedMethod.method,
            assertion: grant.assertion,
          },
          signal,
        )
      : await exchangeTokenForConnector({
          resolvedMethod: resolvedState.resolvedMethod,
          authorizationUrl: stored.authorizationUrl,
          code: grant.code,
          redirectUri: stored.redirectUri,
          state: stored.state,
          codeVerifier: stored.codeVerifier ?? undefined,
          oauthContext: grant.oauthContext,
        });
  signal.throwIfAborted();
  const nativeGrantedScopes =
    grant.grantKind === "auth-code" ? grant.nativeGrantedScopes : undefined;
  const tokenScopes = new Set(token.scopes);
  const grantedScopes =
    nativeGrantedScopes?.filter((scope) => {
      return tokenScopes.has(scope);
    }) ?? token.scopes;
  if (nativeGrantedScopes) {
    // Mobile consent lets athletes uncheck scopes. Do not declare a usable
    // offline connection from the requested-scope fallback in older responses.
    const granted = new Set(grantedScopes);
    if (
      resolvedState.oauthRequestedScopes.some((scope) => {
        return !granted.has(scope);
      }) ||
      !token.outputs.refreshToken ||
      !token.userInfo?.id ||
      !(token.expiresIn && token.expiresIn > 0)
    ) {
      return {
        ok: false,
        response: redirectWithError(
          args.origin,
          args.connectorSlug,
          "Authorize all requested access to connect this account for background use.",
          true,
        ),
      };
    }
  }
  if (
    grant.grantKind === "auth-code" &&
    isAndroidGoogleAuthorization(stored) &&
    !hasRequiredAndroidGoogleGrant(
      resolvedState.oauthRequestedScopes,
      grantedScopes,
      token,
    )
  ) {
    return {
      ok: false,
      response: redirectWithError(
        args.origin,
        args.connectorSlug,
        "Authorize all requested access to connect this account for background use.",
        true,
      ),
    };
  }
  return { ok: true, token, grantedScopes };
}

type PreparedBuiltinCallback = {
  readonly stored: StoredBuiltinOAuthState;
} & BuiltinGrant;

type BuiltinCallback =
  | PreparedBuiltinCallback
  | {
      readonly stored: StoredBuiltinOAuthState;
      readonly grantKind: BuiltinGrantKind;
      readonly query: ConnectorProviderQuery;
    };

const completeClaimedConnectorCallback$ = command(
  async (
    { get, set },
    args: {
      readonly origin: string;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly callback: BuiltinCallback;
    },
    signal: AbortSignal,
  ): Promise<Response> => {
    const { callback } = args;
    const { stored, grantKind } = callback;
    const { connectorSlug } = stored;
    const resolver = get(connectorActionResolverForSnapshot(args.snapshot));
    const resolvedState = resolveStoredCallbackState({
      origin: args.origin,
      connectorSlug,
      storedState: stored,
      resolver,
      expectedGrantKind: grantKind,
    });
    if (!resolvedState.ok) {
      return nativeConnectorCallbackResponse(resolvedState.response, stored);
    }
    const diagnostics: OAuthCallbackDiagnostics = {
      stage: "exchange_and_profile",
    };
    const callbackResponse = await tapError(
      (async () => {
        const grant = await exchangeAndValidateCallbackGrant(
          {
            origin: args.origin,
            connectorSlug,
            stored,
            resolvedState,
            grant:
              "query" in callback
                ? parseBuiltinGrant(stored, grantKind, callback.query)
                : callback,
          },
          signal,
        );
        if (!grant.ok) {
          return grant.response;
        }
        return await set(
          persistAndFinishBuiltinCallback$,
          {
            ...resolvedState,
            oauthAttemptId: stored.id,
            origin: args.origin,
            connectorSlug,
            token: grant.token,
            grantedScopes: grant.grantedScopes,
            linkGithub: grantKind === "auth-code",
            diagnostics: grantKind === "auth-code" ? diagnostics : undefined,
          },
          signal,
        );
      })(),
      grantKind === "auth-code"
        ? (error) => {
            L.error("OAuth callback failed", {
              connectorSlug,
              authMethodId: resolvedState.resolvedMethod.authMethodId,
              oauthAttemptId: stored.id,
              callbackStage: diagnostics.stage,
              ...oauthFailureDiagnostics(error),
            });
          }
        : undefined,
    );
    signal.throwIfAborted();
    return nativeConnectorCallbackResponse(
      callbackResponse ??
        redirectWithError(
          args.origin,
          connectorSlug,
          grantKind === "openid-auth"
            ? "OpenID authorization failed. Please try again."
            : "OAuth authorization failed. Please try again.",
          true,
        ),
      stored,
    );
  },
);

const claimLegacyCallback$ = command(
  async (
    { set },
    args: {
      readonly connectorSlug: ConnectorSlug;
      readonly query: ConnectorProviderQuery;
      readonly origin: string;
      readonly grantKind: BuiltinGrantKind;
    },
    signal: AbortSignal,
  ): Promise<Response | BuiltinCallback> => {
    const { query, connectorSlug, grantKind, origin } = args;
    const { state } = query;
    const denial =
      grantKind === "auth-code" && query.error
        ? redirectWithError(
            origin,
            connectorSlug,
            query.error_description || query.error,
            true,
          )
        : null;
    if (
      grantKind === "auth-code" &&
      !denial &&
      !(query.code ?? query.auth_code)
    ) {
      if (state) {
        const status = await set(
          getConnectorOAuthStateStatus$,
          { state, target: { kind: "builtin", connectorSlug } },
          signal,
        );
        signal.throwIfAborted();
        if (status.kind !== "usable") {
          return invalidStateRedirectResponse(origin, connectorSlug);
        }
      }
      return redirectWithError(
        origin,
        connectorSlug,
        "Missing authorization code",
        true,
      );
    }
    if (!state) {
      return (
        denial ??
        redirectWithError(
          origin,
          connectorSlug,
          "Missing state parameter",
          true,
        )
      );
    }
    const claimed = await set(
      claimStoredOAuthStateForCallback$,
      { connectorSlug, origin, state },
      signal,
    );
    signal.throwIfAborted();
    if (!claimed.ok) {
      return claimed.response;
    }
    const stored = claimed.storedState;
    return denial
      ? nativeConnectorCallbackResponse(denial, stored)
      : { stored, grantKind, query };
  },
);

const runBuiltinCallback$ = command(
  async (
    { get, set },
    input:
      | {
          readonly connectorSlug: ConnectorSlug;
          readonly query: ConnectorProviderQuery;
        }
      | PreparedBuiltinCallback,
    signal: AbortSignal,
  ) => {
    const origin = appCallbackOrigin();
    const connectorSlug =
      "stored" in input ? input.stored.connectorSlug : input.connectorSlug;
    const grantKind =
      "grantKind" in input
        ? input.grantKind
        : hasOpenIdCallbackFields(input.query)
          ? "openid-auth"
          : "auth-code";
    const state = "stored" in input ? input.stored.state : input.query.state;
    // Combined Slack grants must validate workspace and member identity in the
    // integration callback before either connection can be created.
    if (
      grantKind === "auth-code" &&
      state?.startsWith(SLACK_CONNECTOR_OAUTH_STATE_PREFIX)
    ) {
      return invalidStateRedirectResponse(origin, connectorSlug);
    }
    const catalogDb = get(db$);
    const catalogPlan = connectorRuntimeSlugSelectionReadPlan({
      connectorSlugs: [connectorSlug],
    });
    const snapshot = connectorRuntimeSlugSelectionFromRows(
      catalogPlan.selection,
      await catalogDb
        .select(catalogPlan.columns)
        .from(connectorCatalog)
        .leftJoin(connectorCatalogEntries, catalogPlan.join)
        .where(currentCatalogSchema),
    );
    signal.throwIfAborted();

    const grantError = resolveConnectorWithGrant({
      origin,
      connectorSlug,
      grantKind,
      snapshot,
    });
    if (grantError) {
      return grantError;
    }
    const callback =
      "stored" in input
        ? input
        : await set(
            claimLegacyCallback$,
            { connectorSlug, query: input.query, grantKind, origin },
            signal,
          );
    if (callback instanceof Response) {
      return callback;
    }
    return await set(
      completeClaimedConnectorCallback$,
      { origin, snapshot, callback },
      signal,
    );
  },
);

export const finishBoundBuiltin$ = command(
  async ({ set }, callback: PreparedBuiltinCallback, signal: AbortSignal) => {
    const response = await set(runBuiltinCallback$, callback, signal);
    return callbackResultFromRedirect(response);
  },
);

const callbackBuiltinConnectorInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { connectorSlug } = get(
      pathParamsOf(builtinConnectorsSlugCallbackContract.callback),
    );
    const query = get(queryOf(builtinConnectorsSlugCallbackContract.callback));
    const redirect = await set(
      boundConnectorRedirect$,
      { target: { kind: "builtin", connectorSlug }, query },
      signal,
    );
    if (redirect) {
      return redirect;
    }
    const response = await set(
      runBuiltinCallback$,
      { connectorSlug, query },
      signal,
    );
    if (query.responseMode !== "json") {
      const callbackResult = callbackResultFromRedirect(response);
      const resultUrl =
        connectorNativeDirectCallbackUrl(callbackResult) ??
        connectorCallbackResultUrl(connectorSlug, callbackResult);
      if (nativeConnectorReturn(response)) {
        const nativeResponse = connectorOAuthRedirectResponse(resultUrl);
        nativeResponse.headers.set("Cache-Control", "no-store");
        nativeResponse.headers.set("Referrer-Policy", "no-referrer");
        clearConnectorOAuthCookies(nativeResponse);
        return nativeResponse;
      }
      // Provider callbacks that reach the API directly finish on the App's
      // result page, which is the only connector result surface.
      response.headers.set("location", resultUrl);
      return response;
    }

    set(setResHeader$, "Cache-Control", "no-store");
    for (const cookie of response.headers.getSetCookie()) {
      set(setResHeader$, "Set-Cookie", cookie, { append: true });
    }
    return { status: 200 as const, body: callbackResultFromRedirect(response) };
  },
);

export const builtinConnectorsSlugCallbackRoutes: readonly RouteEntry[] = [
  {
    route: builtinConnectorsSlugCallbackContract.callback,
    handler: callbackBuiltinConnectorInner$,
    responseTransforms: connectorSlugCallbackIosTransforms,
  },
];
