import {
  workspaceMcpService,
  workspaceMcpOnly,
} from "../services/google-workspace-access";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import {
  boundConnectorRedirect$,
  type ConnectorProviderQuery,
} from "../services/connector-oauth-return.service";
import { requestIO } from "../context/request-io";
import { connectorSlugCallbackIosTransforms } from "@okouai/api-contracts/client-transforms/connector-slug-callback";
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
import { connectorGrantScopes } from "@okouai/connectors/connector-auth-method";
import {
  exchangeConnectorAuthCodeWithMethod,
  parseConnectorAuthCodeCallback,
  parseConnectorOpenIdCallback,
  verifyConnectorOpenIdAuthCallbackWithMethod,
  type ConnectorAuthProviderGrantResult,
} from "@okouai/connectors/auth-providers";
import { oauthFailureDiagnostics } from "@okouai/connectors/auth-providers/oauth/error";

import { pathParamsOf, queryOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { publishMemberSignal$ } from "../external/realtime";
import { connectorOAuthSettings } from "../../lib/connector-oauth-settings";
import { resolveConnectorOAuthClient } from "../services/connector-oauth-request.service";
import { logger } from "../../lib/log";
import type { StoredBuiltinOAuthState } from "../services/connector-oauth-state.service";
import { recordConnectorOAuthCompletion$ } from "../services/connector-oauth-completion.service";
import { publishBuiltinConnectorInvalidationAfterCommit$ } from "../services/connector-client-invalidation.service";
import {
  connectorActionResolverForSnapshot,
  type ConnectorActionResolver,
  type ResolvedConnectorActionMethod,
} from "../services/connector-action-resolver.service";
import type { ConnectorRuntimeSelection } from "../services/connector-catalog-runtime.service";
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
  connectorOAuthAccountIds,
  recordConnectorOAuthEvent,
} from "../../lib/connector-oauth-state";
import { openIdRealmForOrigin } from "./connector-openid-auth-start";
import {
  isAndroidGoogleAuthorization,
  isStravaMobileAuthorization,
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
    | "publish_invalidation";
};

type CallbackBaseState = {
  readonly identity: CallbackIdentity;
  readonly oauthClientId: string | null;
  readonly oauthRequestedScopes: readonly string[];
  readonly resolvedMethod: ResolvedConnectorActionMethod;
  readonly account: ConnectorAccountMutationIntent;
  readonly insertConnectionId?: string;
};

function callbackFailure(message: string): ConnectorOauthCallbackResult {
  return { status: "error", message };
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

async function exchangeTokenForConnector(args: {
  readonly resolvedMethod: ResolvedConnectorActionMethod;
  readonly oauthClientId: string | null;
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
  const authClient = resolveConnectorOAuthClient(
    args.resolvedMethod.runtimeMethod,
    { oauthClientId: args.oauthClientId },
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

function resolveStoredCallbackState(args: {
  readonly connectorSlug: ConnectorSlug;
  readonly storedState: StoredBuiltinOAuthState;
  readonly resolver: ConnectorActionResolver;
  readonly expectedGrantKind: BuiltinGrantKind;
}):
  | ({ readonly ok: true } & CallbackBaseState)
  | { readonly ok: false; readonly response: ConnectorOauthCallbackResult } {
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
      response: callbackFailure(
        "Invalid connector auth method - please try again",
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
    oauthClientId: args.storedState.oauthClientId,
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

const persistAndFinishBuiltinCallback$ = command(
  async (
    { set },
    args: CallbackBaseState & {
      readonly oauthAttemptId: string;

      readonly connectorSlug: ConnectorSlug;
      readonly token: ConnectorAuthProviderGrantResult;
      readonly grantedScopes: readonly string[];
      readonly linkGithub: boolean;
      readonly diagnostics?: OAuthCallbackDiagnostics;
    },
    signal: AbortSignal,
  ): Promise<ConnectorOauthCallbackResult> => {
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
        oauthClientId: args.oauthClientId,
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
      return callbackFailure(
        connectorConnectionWriteFailureMessage(result.status),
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
    return {
      status: "success",
      username: result.connector.externalUsername || null,
    };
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
    readonly grant: BuiltinGrant;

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
  | { readonly ok: false; readonly response: ConnectorOauthCallbackResult }
> {
  const { stored, resolvedState, grant } = args;
  recordConnectorOAuthEvent({
    phase: "exchange",
    family: builtinOAuthFamilyByGrant[grant.grantKind],
  });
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
          oauthClientId: resolvedState.oauthClientId,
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
        response: callbackFailure(
          "Authorize all requested access to connect this account for background use.",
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
      response: callbackFailure(
        "Authorize all requested access to connect this account for background use.",
      ),
    };
  }
  return { ok: true, token, grantedScopes };
}

type PreparedBuiltinCallback = {
  readonly stored: StoredBuiltinOAuthState;
} & BuiltinGrant;

const completeClaimedConnectorCallback$ = command(
  async (
    { get, set },
    args: {
      readonly snapshot: ConnectorRuntimeSelection;
      readonly callback: PreparedBuiltinCallback;
    },
    signal: AbortSignal,
  ): Promise<ConnectorOauthCallbackResult> => {
    const { callback } = args;
    const { stored, grantKind } = callback;
    const { connectorSlug } = stored;
    const workspace = workspaceMcpService(connectorSlug);
    if (
      workspace &&
      !workspaceMcpOnly(
        await set(
          loadUserFeatureSwitchContext$,
          stored.orgId,
          stored.userId,
          signal,
        ),
        connectorSlug,
      )
    ) {
      return callbackFailure(
        `${workspace.label} is unavailable for this account`,
      );
    }
    const resolver = get(connectorActionResolverForSnapshot(args.snapshot));
    const resolvedState = resolveStoredCallbackState({
      connectorSlug,
      storedState: stored,
      resolver,
      expectedGrantKind: grantKind,
    });
    if (!resolvedState.ok) {
      return resolvedState.response;
    }
    const diagnostics: OAuthCallbackDiagnostics = {
      stage: "exchange_and_profile",
    };
    const callbackResponse = await tapError(
      (async () => {
        const grant = await exchangeAndValidateCallbackGrant(
          {
            stored,
            resolvedState,
            grant: callback,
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
              callbackStage: diagnostics.stage,
              ...oauthFailureDiagnostics(error),
            });
          }
        : undefined,
    );
    signal.throwIfAborted();
    return (
      callbackResponse ??
      callbackFailure(
        grantKind === "openid-auth"
          ? "OpenID authorization failed. Please try again."
          : "OAuth authorization failed. Please try again.",
      )
    );
  },
);

export const finishBoundBuiltin$ = command(
  async (
    { get, set },
    callback: PreparedBuiltinCallback,
    signal: AbortSignal,
  ) => {
    const {
      stored: { connectorSlug, state },
      grantKind,
    } = callback;
    // Combined Slack grants must validate workspace and member identity in the
    // integration callback before either connection can be created.
    if (
      grantKind === "auth-code" &&
      state.startsWith(SLACK_CONNECTOR_OAUTH_STATE_PREFIX)
    ) {
      return callbackFailure("Invalid state - please try again");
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

    const result = await set(
      completeClaimedConnectorCallback$,
      { snapshot, callback },
      signal,
    );
    return {
      ...result,
      nativeAppReturn: nativeConnectorReturn(callback.stored),
    };
  },
);

const callbackBuiltinConnectorInner$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const { connectorSlug } = get(
      pathParamsOf(builtinConnectorsSlugCallbackContract.callback),
    );
    const query = get(queryOf(builtinConnectorsSlugCallbackContract.callback));
    return set(
      boundConnectorRedirect$,
      { target: { kind: "builtin", connectorSlug }, query },
      signal,
    );
  },
);

export const builtinConnectorsSlugCallbackRoutes: readonly RouteEntry[] = [
  {
    route: builtinConnectorsSlugCallbackContract.callback,
    handler: callbackBuiltinConnectorInner$,
    responseTransforms: connectorSlugCallbackIosTransforms,
  },
];
