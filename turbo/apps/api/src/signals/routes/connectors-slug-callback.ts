import { boundConnectorRedirect$ } from "../services/connector-oauth-return.service";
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
  validateConnectorAuthCodeCallback,
  validateConnectorOpenIdCallback,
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
  clearConnectorOAuthCookies,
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

type ConnectorCallbackQuery = Readonly<Record<string, string | undefined>>;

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
  readonly oauthContext: string | undefined;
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
  readonly grantKind: "auth-code" | "openid-auth";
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
  readonly expectedGrantKind: "auth-code" | "openid-auth";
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
    insertConnectionId:
      args.storedState.accountMutation.intent === "add"
        ? args.storedState.id
        : undefined,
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

function callbackOAuthContext(
  stored: StoredBuiltinOAuthState,
  query: ConnectorCallbackQuery,
): string | undefined {
  const { realmId, domain } = query;
  if (!realmId && !domain) {
    return stored.oauthContext ?? undefined;
  }
  return JSON.stringify({
    ...(stored.oauthContext ? { storedContext: stored.oauthContext } : {}),
    ...(realmId ? { realmId } : {}),
    ...(domain ? { domain } : {}),
  });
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

function hasOpenIdCallbackFields(query: ConnectorCallbackQuery): boolean {
  return Object.keys(query).some((name) => {
    return name.startsWith("openid.");
  });
}

function openIdCallbackInput(
  stored: StoredBuiltinOAuthState,
  query: ConnectorCallbackQuery,
) {
  const callbackParams = Object.fromEntries(
    Object.entries(query).flatMap(([name, value]) => {
      return value === undefined || !name.startsWith("openid.")
        ? []
        : ([[name, value]] as const);
    }),
  );
  return {
    callbackParams,
    expectedReturnTo: stored.redirectUri,
    expectedRealm: storedOpenIdRealm(stored.oauthContext, stored.redirectUri),
  };
}

function stravaMobileScopes(
  stored: StoredBuiltinOAuthState,
  query: ConnectorCallbackQuery,
) {
  return isStravaMobileAuthorization(stored)
    ? (query.scope ?? "").split(/[ ,]+/u).filter(Boolean)
    : undefined;
}

export function validBoundAuthCodeReturn(
  stored: StoredBuiltinOAuthState,
  query: ConnectorCallbackQuery,
) {
  if (query.error) {
    return true;
  }
  if (stravaMobileScopes(stored, query)?.length === 0) {
    return false;
  }
  const validation = safeSync(() => {
    validateConnectorAuthCodeCallback(
      stored.connectorSlug,
      stored.authMethod,
      callbackOAuthContext(stored, query),
    );
  });
  return "ok" in validation;
}

export function validBoundOpenIdReturn(
  stored: StoredBuiltinOAuthState,
  query: ConnectorCallbackQuery,
) {
  const input = openIdCallbackInput(stored, query);
  if (query["openid.mode"] === "cancel") {
    return (
      (query["openid.return_to"] === undefined ||
        query["openid.return_to"] === input.expectedReturnTo) &&
      (query["openid.realm"] === undefined ||
        query["openid.realm"] === input.expectedRealm)
    );
  }
  const validation = safeSync(() => {
    validateConnectorOpenIdCallback(
      stored.connectorSlug,
      stored.authMethod,
      input,
    );
  });
  return "ok" in validation;
}

async function exchangeAndValidateCallbackGrant(
  args: {
    readonly connectorSlug: ConnectorSlug;
    readonly query: ConnectorCallbackQuery;
    readonly origin: string;
    readonly state: string;
    readonly grantKind: "auth-code" | "openid-auth";
    readonly code?: string;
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
  const { stored, resolvedState } = args;
  const token =
    args.grantKind === "openid-auth"
      ? await verifyConnectorOpenIdAuthCallbackWithMethod(
          {
            connectorSlug: resolvedState.resolvedMethod.connectorSlug,
            authMethodId: resolvedState.resolvedMethod.authMethodId,
            method: resolvedState.resolvedMethod.method,
            ...openIdCallbackInput(stored, args.query),
          },
          signal,
        )
      : await exchangeTokenForConnector({
          resolvedMethod: resolvedState.resolvedMethod,
          authorizationUrl: stored.authorizationUrl,
          code: args.code ?? "",
          redirectUri: stored.redirectUri,
          state: args.state,
          codeVerifier: stored.codeVerifier ?? undefined,
          oauthContext: callbackOAuthContext(stored, args.query),
        });
  signal.throwIfAborted();
  const nativeGrantedScopes = stravaMobileScopes(stored, args.query);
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
    args.grantKind === "auth-code" &&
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

const completeClaimedConnectorCallback$ = command(
  async (
    { get, set },
    args: {
      readonly connectorSlug: ConnectorSlug;
      readonly query: ConnectorCallbackQuery;
      readonly origin: string;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly state: string;
      readonly grantKind: "auth-code" | "openid-auth";
      readonly boundState?: StoredBuiltinOAuthState;
      readonly code?: string;
    },
    signal: AbortSignal,
  ): Promise<Response> => {
    const claimedState = args.boundState
      ? { ok: true as const, storedState: args.boundState }
      : await set(
          claimStoredOAuthStateForCallback$,
          {
            connectorSlug: args.connectorSlug,
            origin: args.origin,
            state: args.state,
          },
          signal,
        );
    signal.throwIfAborted();
    if (!claimedState.ok) {
      return claimedState.response;
    }
    const resolver = get(connectorActionResolverForSnapshot(args.snapshot));
    const resolvedState = resolveStoredCallbackState({
      origin: args.origin,
      connectorSlug: args.connectorSlug,
      storedState: claimedState.storedState,
      resolver,
      expectedGrantKind: args.grantKind,
    });
    if (!resolvedState.ok) {
      return nativeConnectorCallbackResponse(
        resolvedState.response,
        claimedState.storedState,
      );
    }
    const stored = claimedState.storedState;
    const diagnostics: OAuthCallbackDiagnostics = {
      stage: "exchange_and_profile",
    };
    const callbackResponse = await tapError(
      (async () => {
        const grant = await exchangeAndValidateCallbackGrant(
          { ...args, stored, resolvedState },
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
            connectorSlug: args.connectorSlug,
            token: grant.token,
            grantedScopes: grant.grantedScopes,
            linkGithub: args.grantKind === "auth-code",
            diagnostics:
              args.grantKind === "auth-code" ? diagnostics : undefined,
          },
          signal,
        );
      })(),
      args.grantKind === "auth-code"
        ? (error) => {
            L.error("OAuth callback failed", {
              connectorSlug: args.connectorSlug,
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
          args.connectorSlug,
          args.grantKind === "openid-auth"
            ? "OpenID authorization failed. Please try again."
            : "OAuth authorization failed. Please try again.",
          true,
        ),
      stored,
    );
  },
);

const handleConnectorCallback$ = command(
  async (
    { set },
    args: {
      readonly connectorSlug: ConnectorSlug;
      readonly query: ConnectorCallbackQuery;
      readonly origin: string;
      readonly snapshot: ConnectorRuntimeSelection;
      readonly grantKind: "auth-code" | "openid-auth";
      readonly boundState?: StoredBuiltinOAuthState;
    },
    signal: AbortSignal,
  ): Promise<Response> => {
    // Combined Slack grants must validate workspace and member identity in the
    // integration callback before either connection can be created.
    if (
      args.grantKind === "auth-code" &&
      args.query.state?.startsWith(SLACK_CONNECTOR_OAUTH_STATE_PREFIX)
    ) {
      return invalidStateRedirectResponse(args.origin, args.connectorSlug);
    }
    const grantError = resolveConnectorWithGrant(args);
    if (grantError) {
      return grantError;
    }
    const state = args.query.state;
    if (args.grantKind === "auth-code") {
      if (args.query.error) {
        let storedState = args.boundState;
        if (state && !storedState) {
          const claimedState = await set(
            claimStoredOAuthStateForCallback$,
            { connectorSlug: args.connectorSlug, origin: args.origin, state },
            signal,
          );
          signal.throwIfAborted();
          if (!claimedState.ok) {
            return claimedState.response;
          }
          storedState = claimedState.storedState;
        }
        const response = redirectWithError(
          args.origin,
          args.connectorSlug,
          args.query.error_description ||
            args.query.error ||
            "OAuth authorization failed",
          true,
        );
        return storedState
          ? nativeConnectorCallbackResponse(response, storedState)
          : response;
      }
      const code = args.query.code ?? args.query.auth_code;
      if (!code) {
        if (state) {
          const status = await set(
            getConnectorOAuthStateStatus$,
            {
              state,
              target: { kind: "builtin", connectorSlug: args.connectorSlug },
            },
            signal,
          );
          signal.throwIfAborted();
          if (status.kind !== "usable") {
            return invalidStateRedirectResponse(
              args.origin,
              args.connectorSlug,
            );
          }
        }
        return redirectWithError(
          args.origin,
          args.connectorSlug,
          "Missing authorization code",
          true,
        );
      }
      if (!state) {
        return redirectWithError(
          args.origin,
          args.connectorSlug,
          "Missing state parameter",
          true,
        );
      }
      return await set(
        completeClaimedConnectorCallback$,
        { ...args, state, code },
        signal,
      );
    }
    if (!state) {
      return redirectWithError(
        args.origin,
        args.connectorSlug,
        "Missing state parameter",
        true,
      );
    }
    return await set(
      completeClaimedConnectorCallback$,
      { ...args, state },
      signal,
    );
  },
);

const runBuiltinCallback$ = command(
  async (
    { get, set },
    {
      connectorSlug,
      query,
      boundState,
    }: {
      readonly connectorSlug: ConnectorSlug;
      readonly query: ConnectorCallbackQuery;
      readonly boundState?: StoredBuiltinOAuthState;
    },
    signal: AbortSignal,
  ) => {
    const origin = appCallbackOrigin();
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

    const response = await set(
      handleConnectorCallback$,
      {
        connectorSlug,
        query,
        boundState,
        origin,
        snapshot,
        grantKind: hasOpenIdCallbackFields(query) ? "openid-auth" : "auth-code",
      },
      signal,
    );
    signal.throwIfAborted();

    return response;
  },
);

export const finishBoundBuiltin$ = command(
  async (
    { set },
    boundState: StoredBuiltinOAuthState,
    query: ConnectorCallbackQuery,
    signal: AbortSignal,
  ) => {
    const response = await set(
      runBuiltinCallback$,
      { connectorSlug: boundState.connectorSlug, query, boundState },
      signal,
    );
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
