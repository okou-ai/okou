import {
  nativeConnectorCallbackResponse,
  nativeConnectorReturn,
} from "./connector-native-app-authorization";
import { connectorCallbackResultUrl } from "../services/connector-native-return";
import { waitUntil } from "../context/wait-until";
import { refreshGetStartedTask$ } from "../services/get-started-task-facts.service";
import {
  prepareCustomConnectorNetworkFetch$,
  type CustomConnectorNetworkSnapshot,
} from "../services/custom-connector-network-authority.service";
import { command } from "ccstate";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { customConnectorOAuth2Contract } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorOauthCallbackResult } from "@okouai/api-contracts/contracts/connectors-slug-callback";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { writeDb$ } from "../external/db";
import {
  claimCustomConnectorOAuthState$,
  getConnectorOAuthStateStatus$,
  type StoredCustomConnectorOAuthState,
} from "../services/connector-oauth-state.service";
import {
  customConnectorOAuth2EffectiveInitialToken as effectiveInitialToken,
  customConnectorOAuthStateMatchesDefinition,
  isCustomConnectorAutomaticOAuthStateContext,
  isCustomConnectorCustomOAuthStateContext,
  decryptCustomConnectorOAuth2Credentials,
  exchangeStandardCustomConnectorOAuth2Code,
  parseValidCustomConnectorOAuthState,
  startCustomConnectorOAuth2$,
  storeCustomConnectorOAuth2Connection$,
  type CustomConnectorOAuthTokenResult,
} from "../services/custom-connector-oauth2.service";
import { exchangeCustomConnectorAutomaticOAuthCode$ } from "../services/custom-connector-automatic-oauth.service";
import {
  McpAutomaticOAuthError,
  mcpAutomaticOAuthResourceMatchesEndpoint,
  validateMcpAutomaticOAuthCallbackIssuer,
} from "../services/mcp-automatic-oauth.service";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import {
  connectorRuntimeWakeupRunColumns,
  connectorRuntimeWakeupCondition,
  publishConnectorRuntimeWakeupRows,
  reportConnectorRuntimeWakeupDiscoveryFailure,
  uniqueConnectorRuntimeTargets,
  type ConnectorRuntimeWakeupBusinessArgs,
} from "../services/connector-runtime-wakeup.service";
import {
  getCustomConnectorById,
  type CustomConnectorOAuthConfigRow,
  type CustomConnectorRow,
} from "../services/custom-connector.service";
import { safeSync, settle, tapError } from "../utils";
import type { RouteEntry } from "../route-entry";
import {
  connectorOAuthRedirectResponse,
  clearConnectorOAuthCookies,
} from "../../lib/connector-oauth-state";
import { env } from "../../lib/env";
import { recordConnectorOAuthCompletion$ } from "../services/connector-oauth-completion.service";
import { connectorConnectionWriteFailureMessage } from "../services/connector-data.service";
import {
  okouMcpOAuthClientMetadata,
  okouMcpOAuthDynamicClientMetadata,
} from "../services/mcp-oauth-client-metadata.service";

const CUSTOM_CONNECTOR_OAUTH_CALLBACK_PATH = "/connectors/custom/callback";

function callbackRedirect(args: {
  readonly origin: string;
  readonly status: "success" | "error";
  readonly message?: string;
}): Response {
  const url = new URL(
    `/connectors/custom/callback/${args.status}`,
    args.origin,
  );
  if (args.message) {
    url.searchParams.set("message", args.message);
  }
  const response = connectorOAuthRedirectResponse(url.toString());
  clearConnectorOAuthCookies(response);
  return response;
}

function callbackError(origin: string, message: string): Response {
  return callbackRedirect({ origin, status: "error", message });
}

function identifyConnectorCallback(
  response: Response,
  connectorId: string,
): Response {
  const location = response.headers.get("Location");
  if (!location) {
    throw new Error("Custom connector callback response is missing a redirect");
  }
  const url = new URL(location);
  url.searchParams.set("customConnectorId", connectorId);
  response.headers.set("Location", url.toString());
  return response;
}

function appOrigin(): string {
  return new URL(env("APP_URL")).origin;
}

function okouOAuthRedirectUri(request: Request): string {
  const [redirectUri] = okouMcpOAuthClientMetadata(request).redirect_uris;
  if (!redirectUri) {
    throw new Error("Okou MCP OAuth callback is unavailable");
  }
  return redirectUri;
}

function callbackResultFromRedirect(
  response: Response,
): ConnectorOauthCallbackResult {
  const location = response.headers.get("location");
  if (!location) {
    throw new Error("Custom connector callback response is missing a redirect");
  }
  const url = new URL(location);
  if (url.pathname === "/connectors/custom/callback/success") {
    return {
      status: "success",
      username: null,
      nativeAppReturn: nativeConnectorReturn(response),
      customConnectorId: url.searchParams.get("customConnectorId") ?? undefined,
    };
  }
  if (url.pathname === "/connectors/custom/callback/error") {
    return {
      status: "error",
      nativeAppReturn: nativeConnectorReturn(response),
      customConnectorId: url.searchParams.get("customConnectorId") ?? undefined,
      message:
        url.searchParams.get("message") ||
        "OAuth authorization failed. Please try again.",
    };
  }
  throw new Error(`Unexpected custom connector callback redirect: ${location}`);
}

const startOAuth2Inner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(customConnectorOAuth2Contract.start));
  const body = await get(bodyResultOf(customConnectorOAuth2Contract.start));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const redirectUri = new URL(
    CUSTOM_CONNECTOR_OAUTH_CALLBACK_PATH,
    appOrigin(),
  ).toString();
  const okouClientMetadata = okouMcpOAuthClientMetadata(get(request$).raw);
  const result = await set(
    startCustomConnectorOAuth2$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      connectorId: params.id,
      redirectUri,
      automaticOAuthClient: {
        redirectUri: okouOAuthRedirectUri(get(request$).raw),
        cimdClientId: okouClientMetadata.client_id,
        dcrClientMetadata: okouMcpOAuthDynamicClientMetadata(get(request$).raw),
      },
      account: body.data.account,
      nativeCallback:
        get(request$).raw.headers.get("x-okou-native-connector-callback") ===
        "ios-https"
          ? "ios-https"
          : undefined,
    },
    signal,
  );
  signal.throwIfAborted();
  if ("status" in result) {
    return result;
  }
  return { status: 200 as const, body: result };
});

function validateClaimedState(storedState: StoredCustomConnectorOAuthState):
  | {
      readonly ok: true;
      readonly context: NonNullable<
        ReturnType<typeof parseValidCustomConnectorOAuthState>
      >;
    }
  | { readonly ok: false } {
  const context = parseValidCustomConnectorOAuthState(storedState);
  if (!context) {
    return { ok: false };
  }
  return { ok: true, context };
}

function isCurrentOAuthCustomConnector(
  connector: CustomConnectorRow | null,
  context: NonNullable<ReturnType<typeof parseValidCustomConnectorOAuthState>>,
): connector is CustomConnectorRow & {
  readonly authMode: "oauth";
  readonly oauthConfig: CustomConnectorOAuthConfigRow;
} {
  return Boolean(
    connector &&
    isCustomConnectorCustomOAuthStateContext(context) &&
    connector.authMode === "oauth" &&
    connector.oauthConfig &&
    customConnectorOAuthStateMatchesDefinition(context, connector),
  );
}

function isCurrentAutomaticOAuthCustomConnector(
  connector: CustomConnectorRow | null,
  context: NonNullable<ReturnType<typeof parseValidCustomConnectorOAuthState>>,
): connector is CustomConnectorRow & {
  readonly kind: "mcp";
  readonly authMode: "automatic";
  readonly oauthConfig: null;
} {
  return Boolean(
    connector &&
    isCustomConnectorAutomaticOAuthStateContext(context) &&
    connector.kind === "mcp" &&
    connector.authMode === "automatic" &&
    connector.oauthConfig === null &&
    mcpAutomaticOAuthResourceMatchesEndpoint(
      context.resource,
      connector.endpoint,
    ) &&
    customConnectorOAuthStateMatchesDefinition(context, connector),
  );
}

type CustomOAuthPersistenceResult =
  | {
      readonly ok: true;
      readonly connectionId: string;
      readonly marketingRewardEventId: string;
    }
  | { readonly ok: false; readonly message: string };

interface CustomOAuthPersistenceArgs {
  readonly definitionUpdatedAt: Date;
  readonly networkSnapshot?: CustomConnectorNetworkSnapshot;
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly storageVersion: number;
  readonly token: CustomConnectorOAuthTokenResult;
  readonly featureContext: FeatureSwitchContext;
  readonly account: ConnectorAccountMutationIntent;
  readonly insertConnectionId?: string;
  readonly automaticOAuthBinding?: {
    readonly issuer: string;
    readonly resource: string;
    readonly resourceMetadataUrl: string | null;
    readonly tokenEndpoint: string;
    readonly clientId: string;
    readonly tokenEndpointAuthMethod:
      "none" | "client_secret_basic" | "client_secret_post";
    readonly registrationMethod: "cimd" | "dcr";
    readonly dcrRegistrationId: string | null;
  };
}

const commitCustomConnectorOAuth2Connection$ = command(
  ({ set }, args: CustomOAuthPersistenceArgs, signal: AbortSignal) => {
    const connectionStorage = set(
      storeCustomConnectorOAuth2Connection$,
      args,
      signal,
    );
    return (async () => {
      const result = await connectionStorage;
      const wakeupDb = set(writeDb$);
      const wakeup: ConnectorRuntimeWakeupBusinessArgs = {
        scope: { orgId: args.orgId, userId: args.userId },
        targets: [{ kind: "custom", customConnectorId: args.connectorId }],
      };
      await (async () => {
        const result = await settle(
          (async () => {
            const targets = uniqueConnectorRuntimeTargets(wakeup.targets);
            if (targets.length === 0) {
              return;
            }
            const rows = await wakeupDb
              .select(connectorRuntimeWakeupRunColumns())
              .from(activeAgentRuns)
              .where(connectorRuntimeWakeupCondition(wakeup.scope));
            await publishConnectorRuntimeWakeupRows({
              scope: wakeup.scope,
              targets,
              rows,
            });
          })(),
        );
        if (!result.ok) {
          reportConnectorRuntimeWakeupDiscoveryFailure({
            orgId: wakeup.scope.orgId,
            scopedToUser: wakeup.scope.userId !== undefined,
            targetCount: uniqueConnectorRuntimeTargets(wakeup.targets).length,
            error: result.error,
          });
        }
      })();
      return result;
    })();
  },
);

const persistCustomConnectorOAuth2Connection$ = command(
  async (
    { set },
    args: CustomOAuthPersistenceArgs,
    signal: AbortSignal,
  ): Promise<CustomOAuthPersistenceResult> => {
    const result = await set(
      commitCustomConnectorOAuth2Connection$,
      args,
      signal,
    );
    if (result.kind !== "stored") {
      const status =
        result.kind === "missing"
          ? "accountNotFound"
          : result.kind === "ambiguous"
            ? "accountAmbiguous"
            : "siblingDisabled";
      return {
        ok: false,
        message: connectorConnectionWriteFailureMessage(status),
      };
    }
    signal.throwIfAborted();
    return {
      ok: true,
      connectionId: result.connectionId,
      marketingRewardEventId: result.marketingRewardEventId,
    };
  },
);

function customConnectorOAuthPersistenceResult(
  result: CustomOAuthPersistenceResult | undefined,
): CustomOAuthPersistenceResult {
  if (!result) {
    return {
      ok: false,
      message: "OAuth token exchange failed - please try again",
    };
  }
  return result;
}

const codeLessCustomOAuthCallbackResponse$ = command(
  async (
    { set },
    args: { readonly origin: string; readonly state: string },
    signal: AbortSignal,
  ): Promise<Response> => {
    const status = await set(
      getConnectorOAuthStateStatus$,
      { state: args.state, target: { kind: "custom" } },
      signal,
    );
    signal.throwIfAborted();
    return status.kind === "usable"
      ? callbackError(appOrigin(), "Missing authorization code")
      : callbackError(args.origin, "Invalid OAuth state - please try again");
  },
);

const completeAutomaticOAuthCallback$ = command(
  async (
    { set },
    args: {
      readonly request: Request;
      readonly state: StoredCustomConnectorOAuthState;
      readonly connector: CustomConnectorRow & {
        readonly kind: "mcp";
        readonly authMode: "automatic";
        readonly oauthConfig: null;
      };
      readonly context: NonNullable<
        ReturnType<typeof parseValidCustomConnectorOAuthState>
      > & { readonly authMode: "automatic" };
      readonly authorizationCode: string;
      readonly iss: string | undefined;
      readonly featureContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<CustomOAuthPersistenceResult> => {
    const completed = await tapError(
      (async () => {
        if (!args.state.codeVerifier) {
          throw new McpAutomaticOAuthError(
            { kind: "binding-drift", reason: "binding-drift" },
            "Automatic OAuth state is missing its PKCE verifier",
          );
        }
        const clientMetadata = okouMcpOAuthClientMetadata(args.request);
        if (args.state.redirectUri !== okouOAuthRedirectUri(args.request)) {
          throw new McpAutomaticOAuthError(
            { kind: "binding-drift", reason: "binding-drift" },
            "Automatic OAuth callback changed",
          );
        }
        const network = await set(
          prepareCustomConnectorNetworkFetch$,
          {
            connector: args.connector,
            setupSnapshot: args.context.networkSnapshot ?? null,
          },
          signal,
        );
        const token = await set(
          exchangeCustomConnectorAutomaticOAuthCode$,
          {
            context: args.context,
            fetchFn: network.fetch,
            redirectUri: args.state.redirectUri,
            cimdClientId: clientMetadata.client_id,
            code: args.authorizationCode,
            iss: args.iss,
            codeVerifier: args.state.codeVerifier,
            featureContext: args.featureContext,
          },
          signal,
        );
        signal.throwIfAborted();
        return await set(
          persistCustomConnectorOAuth2Connection$,
          {
            orgId: args.state.orgId,
            userId: args.state.userId,
            connectorId: args.connector.id,
            storageVersion: args.connector.storageVersion,
            definitionUpdatedAt: args.connector.updatedAt,
            networkSnapshot: network.snapshot,
            token: effectiveInitialToken(token, args.state.authorizationUrl),
            featureContext: args.featureContext,
            account: args.state.accountMutation,
            insertConnectionId:
              args.state.accountMutation.intent === "add"
                ? args.state.id
                : undefined,
            automaticOAuthBinding: {
              issuer: args.context.issuer,
              resource: args.context.resource,
              resourceMetadataUrl: args.context.resourceMetadataUrl,
              tokenEndpoint: args.context.tokenEndpoint,
              clientId: args.context.clientId,
              tokenEndpointAuthMethod: args.context.tokenEndpointAuthMethod,
              registrationMethod: args.context.registrationMethod,
              dcrRegistrationId:
                args.context.registrationMethod === "dcr"
                  ? args.context.dcrRegistrationId
                  : null,
            },
          },
          signal,
        );
      })(),
    );
    signal.throwIfAborted();
    return customConnectorOAuthPersistenceResult(completed);
  },
);

const completeCustomOAuthCallback$ = command(
  async (
    { set },
    args: {
      readonly state: StoredCustomConnectorOAuthState;
      readonly connector: CustomConnectorRow & {
        readonly authMode: "oauth";
        readonly oauthConfig: CustomConnectorOAuthConfigRow;
      };
      readonly authorizationCode: string;
      readonly context: NonNullable<
        ReturnType<typeof parseValidCustomConnectorOAuthState>
      > & { readonly authMode: "oauth" };
      readonly featureContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<CustomOAuthPersistenceResult> => {
    if (args.connector.oauthConfig.providerAdapter !== "standard") {
      return {
        ok: false,
        message: "OAuth callback was sent to the wrong connector endpoint",
      };
    }
    const credentials = await tapError(
      decryptCustomConnectorOAuth2Credentials(
        args.connector,
        args.featureContext,
      ),
    );
    signal.throwIfAborted();
    if (!credentials) {
      return { ok: false, message: "Could not read OAuth client credentials" };
    }
    const completed = await tapError(
      (async () => {
        const network = await set(
          prepareCustomConnectorNetworkFetch$,
          {
            connector: args.connector,
            setupSnapshot: args.context.networkSnapshot ?? null,
          },
          signal,
        );
        const token = await exchangeStandardCustomConnectorOAuth2Code(
          {
            config: args.connector.oauthConfig,
            fetchFn: network.fetch,
            clientSecret: credentials.clientSecret,
            code: args.authorizationCode,
            codeVerifier: args.state.codeVerifier,
            redirectUri: args.state.redirectUri,
          },
          signal,
        );
        signal.throwIfAborted();
        return await set(
          persistCustomConnectorOAuth2Connection$,
          {
            orgId: args.state.orgId,
            userId: args.state.userId,
            connectorId: args.connector.id,
            storageVersion: args.connector.storageVersion,
            definitionUpdatedAt: args.connector.updatedAt,
            networkSnapshot: network.snapshot,
            token: effectiveInitialToken(token, args.state.authorizationUrl),
            featureContext: args.featureContext,
            account: args.state.accountMutation,
            insertConnectionId:
              args.state.accountMutation.intent === "add"
                ? args.state.id
                : undefined,
          },
          signal,
        );
      })(),
    );
    signal.throwIfAborted();
    return customConnectorOAuthPersistenceResult(completed);
  },
);

const completeCurrentOAuthCallback$ = command(
  async (
    { set },
    args: {
      readonly request: Request;
      readonly state: StoredCustomConnectorOAuthState;
      readonly connector: CustomConnectorRow;
      readonly context: NonNullable<
        ReturnType<typeof parseValidCustomConnectorOAuthState>
      >;
      readonly authorizationCode: string;
      readonly iss: string | undefined;
      readonly featureContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<CustomOAuthPersistenceResult> => {
    if (isCustomConnectorAutomaticOAuthStateContext(args.context)) {
      if (
        !isCurrentAutomaticOAuthCustomConnector(args.connector, args.context)
      ) {
        throw new Error(
          "Custom connector OAuth configuration changed during callback",
        );
      }
      return await set(
        completeAutomaticOAuthCallback$,
        {
          request: args.request,
          state: args.state,
          connector: args.connector,
          context: args.context,
          authorizationCode: args.authorizationCode,
          iss: args.iss,
          featureContext: args.featureContext,
        },
        signal,
      );
    }
    if (!isCurrentOAuthCustomConnector(args.connector, args.context)) {
      throw new Error(
        "Custom connector OAuth configuration changed during callback",
      );
    }
    return await set(
      completeCustomOAuthCallback$,
      {
        state: args.state,
        connector: args.connector,
        context: args.context,
        authorizationCode: args.authorizationCode,
        featureContext: args.featureContext,
      },
      signal,
    );
  },
);

function customOAuthCallbackIssuerMatches(
  context: NonNullable<ReturnType<typeof parseValidCustomConnectorOAuthState>>,
  issuer: string | undefined,
): boolean {
  if (!isCustomConnectorAutomaticOAuthStateContext(context)) {
    return true;
  }
  const validation = safeSync(() => {
    validateMcpAutomaticOAuthCallbackIssuer(context, issuer);
    return true;
  });
  return "ok" in validation;
}

const completeOAuth2Callback$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const query = get(queryOf(customConnectorOAuth2Contract.callback));
    const defaultOrigin = new URL(env("APP_URL")).origin;
    const oauthState = query.state;
    const authorizationCode = query.code ?? "";
    const providerError = query.error;
    if (!oauthState) {
      return callbackError(defaultOrigin, "Missing OAuth state");
    }
    if (!providerError && !authorizationCode) {
      return await set(
        codeLessCustomOAuthCallbackResponse$,
        { origin: defaultOrigin, state: oauthState },
        signal,
      );
    }
    const claimed = await set(
      claimCustomConnectorOAuthState$,
      oauthState,
      signal,
    );
    signal.throwIfAborted();
    if (claimed.kind !== "usable") {
      return callbackError(
        defaultOrigin,
        "Invalid OAuth state - please try again",
      );
    }
    const origin = appOrigin();
    const nativeResponse = (response: Response) => {
      return nativeConnectorCallbackResponse(response, claimed.state);
    };
    const state = validateClaimedState(claimed.state);
    if (!state.ok) {
      return nativeResponse(
        callbackError(origin, "Invalid OAuth state - please try again"),
      );
    }
    const connectorResponse = (response: Response) => {
      return nativeResponse(
        identifyConnectorCallback(response, state.context.connectorId),
      );
    };
    const automaticContext = isCustomConnectorAutomaticOAuthStateContext(
      state.context,
    )
      ? state.context
      : null;
    if (!customOAuthCallbackIssuerMatches(state.context, query.iss)) {
      return connectorResponse(
        callbackError(
          origin,
          "OAuth authorization issuer did not match - please try again",
        ),
      );
    }
    if (providerError) {
      return connectorResponse(
        callbackError(origin, query.error_description ?? providerError),
      );
    }
    const connector = await get(
      getCustomConnectorById({
        orgId: claimed.state.orgId,
        connectorId: state.context.connectorId,
      }),
    );
    signal.throwIfAborted();
    const currentCustom = isCurrentOAuthCustomConnector(
      connector,
      state.context,
    );
    const currentAutomatic = automaticContext
      ? isCurrentAutomaticOAuthCustomConnector(connector, automaticContext)
      : false;
    if (!currentCustom && !currentAutomatic) {
      return connectorResponse(
        callbackError(
          origin,
          "Custom connector OAuth configuration changed - please try again",
        ),
      );
    }
    if (!connector) {
      throw new Error("Validated custom connector is unavailable");
    }
    const featureContext = await get(
      userFeatureSwitchContext(claimed.state.orgId, claimed.state.userId),
    );
    signal.throwIfAborted();
    const persistence = await set(
      completeCurrentOAuthCallback$,
      {
        request: get(request$).raw,
        state: claimed.state,
        connector,
        context: state.context,
        authorizationCode,
        iss: query.iss,
        featureContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!persistence.ok) {
      return connectorResponse(callbackError(origin, persistence.message));
    }
    if (persistence.marketingRewardEventId) {
      waitUntil(
        set(refreshGetStartedTask$, persistence.marketingRewardEventId, signal),
      );
    }
    await set(
      recordConnectorOAuthCompletion$,
      {
        attemptId: claimed.state.id,
        connectionId: persistence.connectionId,
        orgId: claimed.state.orgId,
        userId: claimed.state.userId,
      },
      signal,
    );
    signal.throwIfAborted();
    return connectorResponse(callbackRedirect({ origin, status: "success" }));
  },
);

const callbackOAuth2$ = command(async ({ get, set }, signal: AbortSignal) => {
  const query = get(queryOf(customConnectorOAuth2Contract.callback));
  const response = await set(completeOAuth2Callback$, signal);
  signal.throwIfAborted();
  if (query.responseMode !== "json") {
    const nativeReturn = nativeConnectorReturn(response);
    if (nativeReturn) {
      response.headers.set(
        "Location",
        connectorCallbackResultUrl(
          "custom",
          callbackResultFromRedirect(response),
        ),
      );
    }
    return response;
  }
  set(setResHeader$, "Cache-Control", "no-store");
  for (const cookie of response.headers.getSetCookie()) {
    set(setResHeader$, "Set-Cookie", cookie, { append: true });
  }
  return { status: 200 as const, body: callbackResultFromRedirect(response) };
});

export const customConnectorOAuth2Routes: readonly RouteEntry[] = [
  {
    route: customConnectorOAuth2Contract.start,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "connector:write",
      },
      startOAuth2Inner$,
    ),
  },
  {
    route: customConnectorOAuth2Contract.callback,
    handler: callbackOAuth2$,
  },
];
