import { finishBoundFeishuConnector$ } from "./feishu-oauth";
import {
  connectorHttpsReturn,
  connectorCallbackResultUrl,
  connectorNativeDirectCallbackUrl,
} from "../services/connector-native-return";
import {
  boundConnectorRedirect$,
  type ConnectorProviderQuery,
} from "../services/connector-oauth-return.service";
import {
  prepareConnectorBinding$,
  setConnectorProofCookie$,
} from "../services/connector-oauth-binding.service";
import { and, eq, exists, isNull, or } from "drizzle-orm";
import { uuid } from "zod";
import {
  FEISHU_PLATFORMS,
  feishuPlatformFromTokenUrl,
  type FeishuPlatform,
} from "@okouai/core/feishu-platform";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { badRequestMessage, notFound } from "../../lib/error";
import { writeDb$ } from "../external/db";
import {
  feishuAppCallbackUrl,
  isFeishuInstallationEnabled$,
} from "../services/feishu-config";
import {
  ensureManagedFeishuConnector$,
  feishuConnectorAccountMutationFromRows,
  feishuConnectorAccountMutationReadPlan,
} from "../services/feishu-custom-connector.service";
import { requestIO } from "../context/request-io";
import { publishCustomConnectorChanged$ } from "../services/connector-client-invalidation.service";
import {
  nativeConnectorCallbackResponse,
  nativeConnectorReturn,
} from "./connector-native-app-authorization";
import { connectorNativeCallbackSchema } from "@okouai/api-contracts/validators/connectors";
import { publishGetStartedTaskRefresh$ } from "../services/get-started-task-facts.service";
import { prepareCustomConnectorNetworkFetch$ } from "../services/custom-connector-network-authority.service";
import { OAuthError } from "@modelcontextprotocol/client";
import {
  isOAuthProviderHttpError,
  standardOAuthErrorCode,
} from "@okouai/connectors/auth-providers/oauth/error";
import { command } from "ccstate";
import { customConnectorOAuthStartPublicOAuthIosTransforms } from "@okouai/api-contracts/client-transforms/custom-connector-public-oauth";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { customConnectorOAuth2Contract } from "@okouai/api-contracts/contracts/custom-connectors";
import type { ConnectorOauthCallbackResult } from "@okouai/api-contracts/contracts/connectors-slug-callback";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import {
  claimCustomConnectorOAuthState$,
  getConnectorOAuthStateStatus$,
  type StoredCustomConnectorOAuthState,
} from "../services/connector-oauth-state.service";
import { CustomConnectorNetworkError } from "../services/custom-connector-network-error";
import {
  McpOAuthUnattributedResponseError,
  McpOAuthUnsafeUrlError,
} from "../services/mcp-oauth-safe-fetch.service";
import {
  CustomConnectorOAuthTokenResponseError,
  CustomConnectorOAuthTokenTransportError,
  customConnectorOAuth2EffectiveInitialToken as effectiveInitialToken,
  customConnectorOAuthStateMatchesDefinition,
  isCustomConnectorAutomaticOAuthStateContext,
  isCustomConnectorCustomOAuthStateContext,
  decryptCustomConnectorOAuth2Credentials,
  exchangeStandardCustomConnectorOAuth2Code,
  parseValidCustomConnectorOAuthState,
  loadCustomOAuthStartDefinition$,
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
import { publishBestEffortConnectorRuntimeWakeups$ } from "../services/connector-runtime-wakeup.service";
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

function feishuInstallationIdFromSlug(
  slug: string,
  platform: FeishuPlatform,
): string | null {
  const prefix = `_${platform}-`;
  if (!slug.startsWith(prefix)) {
    return null;
  }
  const parsed = uuid().safeParse(slug.slice(prefix.length));
  return parsed.success ? parsed.data : null;
}

const loadManagedFeishuInstallation$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly platform: FeishuPlatform;
      readonly installationId: string;
      readonly clientId: string;
    },
    signal: AbortSignal,
  ) => {
    const { installationId, platform } = args;
    const db = set(writeDb$);
    const [installation] = await db
      .select({
        id: feishuOrgInstallations.id,
        orgId: feishuOrgInstallations.orgId,
        platform: feishuOrgInstallations.platform,
        installationType: feishuOrgInstallations.installationType,
        setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
        removedAt: feishuOrgInstallations.removedAt,
        ownerUserId: feishuOrgInstallations.ownerUserId,
      })
      .from(feishuOrgInstallations)
      .where(
        and(
          eq(feishuOrgInstallations.id, installationId),
          eq(feishuOrgInstallations.platform, platform),
          eq(feishuOrgInstallations.appId, args.clientId),
          eq(feishuOrgInstallations.installationType, "custom"),
          isNull(feishuOrgInstallations.removedAt),
          or(
            eq(feishuOrgInstallations.orgId, args.orgId),
            exists(
              db
                .select({ id: feishuOrgConnections.id })
                .from(feishuOrgConnections)
                .where(
                  and(
                    eq(
                      feishuOrgConnections.installationId,
                      feishuOrgInstallations.id,
                    ),
                    eq(feishuOrgConnections.userId, args.userId),
                    eq(feishuOrgConnections.orgId, args.orgId),
                  ),
                ),
            ),
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return installation;
  },
);

const resolveManagedFeishuOAuthStart$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connector: CustomConnectorRow;
      readonly account: ConnectorAccountMutationIntent;
    },
    signal: AbortSignal,
  ) => {
    if (
      args.connector.kind !== "http" ||
      args.connector.authMode !== "oauth" ||
      args.connector.oauthConfig?.providerAdapter !== "feishu"
    ) {
      return null;
    }
    const platform = feishuPlatformFromTokenUrl(
      args.connector.oauthConfig.tokenUrl,
    );
    const installationId = feishuInstallationIdFromSlug(
      args.connector.slug,
      platform,
    );
    if (!installationId) {
      return { response: notFound("Custom connector not found") } as const;
    }
    const installation = await set(
      loadManagedFeishuInstallation$,
      {
        platform,
        installationId,
        orgId: args.orgId,
        userId: args.userId,
        clientId: args.connector.oauthConfig.clientId,
      },
      signal,
    );
    const providerName = FEISHU_PLATFORMS[platform].name;
    if (!installation) {
      return { response: notFound(`${providerName} bot not found`) } as const;
    }
    if (
      !(await set(isFeishuInstallationEnabled$, installation, signal, {
        useWriteDb: true,
      }))
    ) {
      return {
        response: badRequestMessage(
          `${providerName} integration is not enabled`,
        ),
      } as const;
    }
    if (!installation.setupCompletedAt) {
      return {
        response: badRequestMessage(
          `Finish setting up this ${providerName} bot before connecting.`,
        ),
      } as const;
    }
    const connectorId = await set(
      ensureManagedFeishuConnector$,
      {
        orgId: args.orgId,
        userId: args.userId,
        installationId: installation.id,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!connectorId || connectorId !== args.connector.id) {
      return {
        response: notFound(`${providerName} connector not found`),
      } as const;
    }
    const accountPlan = feishuConnectorAccountMutationReadPlan({
      orgId: args.orgId,
      installationId: installation.id,
      userId: args.userId,
    });
    const rows = await set(writeDb$)
      .select({
        ...accountPlan.columns,
        externalId: accountPlan.from.externalId,
      })
      .from(accountPlan.from)
      .where(accountPlan.condition)
      .limit(2);
    signal.throwIfAborted();
    const account = feishuConnectorAccountMutationFromRows(rows);
    const expectedOpenId = rows[0]?.externalId;
    if (
      (args.account.intent === "reconnect" &&
        (account.intent !== "reconnect" ||
          args.account.connectionId !== account.connectionId)) ||
      (account.intent === "reconnect" && !expectedOpenId)
    ) {
      return { response: notFound("Connector account not found") } as const;
    }
    return {
      redirectUri: feishuAppCallbackUrl(platform),
      account,
      feishuContext: {
        installationId: installation.id,
        completionTarget: "custom" as const,
        ...(expectedOpenId ? { expectedOpenId } : {}),
      },
    } as const;
  },
);

const startOAuth2Inner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(pathParamsOf(customConnectorOAuth2Contract.start));
  const body = await get(bodyResultOf(customConnectorOAuth2Contract.start));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const scope = {
    userId: auth.userId,
    orgId: auth.orgId,
    connectorId: params.id,
  };
  const existing = await set(loadCustomOAuthStartDefinition$, scope, signal);
  if (!existing) {
    return notFound("Custom connector not found");
  }
  const managedFeishu = await set(
    resolveManagedFeishuOAuthStart$,
    { ...scope, connector: existing, account: body.data.account },
    signal,
  );
  if (managedFeishu && "response" in managedFeishu) {
    return managedFeishu.response;
  }
  const okouClientMetadata = okouMcpOAuthClientMetadata(get(request$).raw);
  const nativeCallbackHeader = connectorNativeCallbackSchema.safeParse(
    get(request$).raw.headers.get("x-okou-native-connector-callback"),
  );
  const binding = set(prepareConnectorBinding$, {
    completion: body.data.completion,
    family: "custom",
    nativeCallback: nativeCallbackHeader.data,
  });
  if (!binding.ok) {
    return binding.response;
  }
  const result = await set(
    startCustomConnectorOAuth2$,
    {
      completionBinding: binding.binding,
      ...scope,
      ...(managedFeishu ?? {
        connector: existing,
        redirectUri: new URL(
          CUSTOM_CONNECTOR_OAUTH_CALLBACK_PATH,
          appOrigin(),
        ).toString(),
        account: body.data.account,
      }),
      automaticOAuthClient: {
        redirectUri: okouOAuthRedirectUri(get(request$).raw),
        cimdClientId: okouClientMetadata.client_id,
        dcrClientMetadata: okouMcpOAuthDynamicClientMetadata(get(request$).raw),
      },
      nativeCallback: nativeCallbackHeader.success
        ? nativeCallbackHeader.data
        : undefined,
    },
    signal,
  );
  signal.throwIfAborted();
  if ("status" in result) {
    return result;
  }
  if (result.result === "authorization") {
    set(setConnectorProofCookie$, result.oauthAttemptId, binding.cookie);
  }
  return { status: 200 as const, body: result };
});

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
      readonly getStartedTaskEventId: string;
    }
  | { readonly ok: false; readonly message: string };

interface CustomOAuthPersistenceArgs {
  readonly definitionUpdatedAt: Date;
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

const persistCustomConnectorOAuth2Connection$ = command(
  async (
    { set },
    args: CustomOAuthPersistenceArgs,
    signal: AbortSignal,
  ): Promise<CustomOAuthPersistenceResult> => {
    const result = await set(
      storeCustomConnectorOAuth2Connection$,
      args,
      signal,
    );
    if (result.kind === "stored") {
      await set(publishCustomConnectorChanged$, args, args.connectorId);
    }
    await set(publishBestEffortConnectorRuntimeWakeups$, {
      scope: { orgId: args.orgId, userId: args.userId },
      targets: [{ kind: "custom", customConnectorId: args.connectorId }],
    });
    signal.throwIfAborted();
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
    return {
      ok: true,
      connectionId: result.connectionId,
      getStartedTaskEventId: result.getStartedTaskEventId,
    };
  },
);

const GENERIC_OAUTH_TOKEN_EXCHANGE_FAILURE_MESSAGE =
  "OAuth token exchange failed - please try again";

function safeOAuthErrorCodeMessage(
  oauthCode: string | undefined,
): string | null {
  switch (oauthCode) {
    case "invalid_client": {
      return "OAuth client authentication failed (invalid_client) - check client ID, client secret, and token endpoint authentication method";
    }
    case "invalid_grant": {
      return "OAuth authorization code was rejected or expired (invalid_grant) - please try again";
    }
    case "invalid_request": {
      return "OAuth token request was rejected (invalid_request) - check redirect URI, PKCE, and authorization parameters";
    }
    case "unauthorized_client": {
      return "OAuth client is not authorized for this grant type (unauthorized_client)";
    }
    case "invalid_scope": {
      return "OAuth provider rejected the requested scopes (invalid_scope)";
    }
    case "server_error":
    case "temporarily_unavailable": {
      return "OAuth provider is temporarily unavailable - please try again later";
    }
    default: {
      return null;
    }
  }
}

function safeAutomaticOAuthCallbackErrorMessage(
  error: McpAutomaticOAuthError,
): string {
  switch (error.kind) {
    case "binding-drift": {
      return "Automatic MCP OAuth configuration changed during authorization - please try again";
    }
    case "temporary": {
      return "OAuth provider is temporarily unavailable - please try again later";
    }
    case "network": {
      return "Could not reach the OAuth provider token endpoint - please try again";
    }
    case "unsafe": {
      return "OAuth provider endpoint URL is not allowed or could not be resolved - check the connector configuration";
    }
    default: {
      return GENERIC_OAUTH_TOKEN_EXCHANGE_FAILURE_MESSAGE;
    }
  }
}

function safeCustomOAuthCallbackErrorMessage(error: unknown): string {
  const oauthError =
    error instanceof OAuthError
      ? error
      : error instanceof McpAutomaticOAuthError &&
          error.cause instanceof OAuthError
        ? error.cause
        : null;
  if (oauthError) {
    const codeMessage = safeOAuthErrorCodeMessage(
      standardOAuthErrorCode(oauthError.code),
    );
    if (codeMessage) {
      return codeMessage;
    }
  }
  if (isOAuthProviderHttpError(error)) {
    const codeMessage = safeOAuthErrorCodeMessage(
      standardOAuthErrorCode(error.oauthError),
    );
    if (codeMessage) {
      return codeMessage;
    }
    return `OAuth provider rejected token exchange (HTTP ${error.status}) - please try again`;
  }
  if (error instanceof CustomConnectorOAuthTokenResponseError) {
    switch (error.code) {
      case "invalid_expires_in": {
        return "OAuth provider returned an invalid token expiry (expires_in)";
      }
      case "invalid_access_token": {
        return "OAuth provider returned an invalid access token";
      }
      case "invalid_response": {
        return "OAuth provider returned an invalid token response";
      }
    }
  }
  if (error instanceof McpAutomaticOAuthError) {
    return safeAutomaticOAuthCallbackErrorMessage(error);
  }
  if (error instanceof McpOAuthUnsafeUrlError) {
    return "OAuth provider token URL is not allowed or could not be resolved - check the token URL";
  }
  if (error instanceof McpOAuthUnattributedResponseError) {
    return error.message;
  }
  if (error instanceof CustomConnectorOAuthTokenTransportError) {
    return "Could not reach the OAuth provider token endpoint - please try again";
  }
  if (error instanceof CustomConnectorNetworkError) {
    return "Custom connector network authentication is unavailable - check the connector network settings";
  }
  return GENERIC_OAUTH_TOKEN_EXCHANGE_FAILURE_MESSAGE;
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

const exchangeCustomCallbackToken$ = command(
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
      readonly clientSecret: string | null | undefined;
    },
    signal: AbortSignal,
  ): Promise<CustomConnectorOAuthTokenResult> => {
    const network = set(
      prepareCustomConnectorNetworkFetch$,
      { connector: args.connector },
      signal,
    );
    if (isCustomConnectorAutomaticOAuthStateContext(args.context)) {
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
      return await set(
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
    }
    if (
      !isCurrentOAuthCustomConnector(args.connector, args.context) ||
      args.clientSecret === undefined ||
      (args.connector.oauthConfig.tokenEndpointAuthMethod !== "none" &&
        args.clientSecret === null)
    ) {
      throw new Error(
        "Custom connector OAuth configuration changed during callback",
      );
    }
    return await exchangeStandardCustomConnectorOAuth2Code(
      {
        config: args.connector.oauthConfig,
        fetchFn: network.fetch,
        clientSecret: args.clientSecret,
        code: args.authorizationCode,
        codeVerifier: args.state.codeVerifier,
        redirectUri: args.state.redirectUri,
      },
      signal,
    );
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
    const automatic = isCustomConnectorAutomaticOAuthStateContext(args.context)
      ? args.context
      : null;
    let clientSecret: string | null | undefined;
    if (automatic) {
      if (!isCurrentAutomaticOAuthCustomConnector(args.connector, automatic)) {
        throw new Error(
          "Custom connector OAuth configuration changed during callback",
        );
      }
    } else {
      if (!isCurrentOAuthCustomConnector(args.connector, args.context)) {
        throw new Error(
          "Custom connector OAuth configuration changed during callback",
        );
      }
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
        return {
          ok: false,
          message: "Could not read OAuth client credentials",
        };
      }
      clientSecret = credentials.clientSecret;
    }
    const completed = await settle(
      (async () => {
        const token = await set(
          exchangeCustomCallbackToken$,
          { ...args, clientSecret },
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
            token: effectiveInitialToken(token, args.state.authorizationUrl),
            featureContext: args.featureContext,
            account: args.state.accountMutation,
            insertConnectionId:
              args.state.accountMutation.intent === "add"
                ? args.state.id
                : undefined,
            ...(automatic
              ? {
                  automaticOAuthBinding: {
                    issuer: automatic.issuer,
                    resource: automatic.resource,
                    resourceMetadataUrl: automatic.resourceMetadataUrl,
                    tokenEndpoint: automatic.tokenEndpoint,
                    clientId: automatic.clientId,
                    tokenEndpointAuthMethod: automatic.tokenEndpointAuthMethod,
                    registrationMethod: automatic.registrationMethod,
                    dcrRegistrationId:
                      automatic.registrationMethod === "dcr"
                        ? automatic.dcrRegistrationId
                        : null,
                  },
                }
              : {}),
          },
          signal,
        );
      })(),
      signal,
    );
    signal.throwIfAborted();
    if (!completed.ok) {
      return {
        ok: false,
        message: safeCustomOAuthCallbackErrorMessage(completed.error),
      };
    }
    return completed.value;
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

export function validBoundCustomReturn(
  stored: StoredCustomConnectorOAuthState,
  query: ConnectorProviderQuery,
  request: Request,
) {
  const context = parseValidCustomConnectorOAuthState(stored);
  if (!context) {
    return false;
  }
  if (isCustomConnectorAutomaticOAuthStateContext(context)) {
    return (
      !!stored.codeVerifier &&
      stored.redirectUri === okouOAuthRedirectUri(request) &&
      customOAuthCallbackIssuerMatches(context, query.iss)
    );
  }
  if (context.providerContext) {
    return (
      context.providerContext.completionTarget === "custom" &&
      (stored.redirectUri === feishuAppCallbackUrl("feishu") ||
        stored.redirectUri === feishuAppCallbackUrl("lark"))
    );
  }
  return (
    stored.redirectUri ===
    new URL(CUSTOM_CONNECTOR_OAUTH_CALLBACK_PATH, appOrigin()).toString()
  );
}

const legacyOAuth2Callback$ = command(
  async (
    { set },
    query: ConnectorProviderQuery,
    signal: AbortSignal,
  ): Promise<Response> => {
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
    return await set(
      completeClaimedCustomCallback$,
      claimed.state,
      query,
      signal,
    );
  },
);

const completeClaimedCustomCallback$ = command(
  async (
    { get, set },
    stored: StoredCustomConnectorOAuthState,
    query: ConnectorProviderQuery,
    signal: AbortSignal,
  ): Promise<Response> => {
    const authorizationCode = query.code ?? "";
    const providerError = query.error;
    const origin = appOrigin();
    const nativeResponse = (response: Response) => {
      return nativeConnectorCallbackResponse(response, stored);
    };
    const context = parseValidCustomConnectorOAuthState(stored);
    if (!context) {
      return nativeResponse(
        callbackError(origin, "Invalid OAuth state - please try again"),
      );
    }
    const connectorResponse = (response: Response) => {
      return nativeResponse(
        identifyConnectorCallback(response, context.connectorId),
      );
    };
    const automaticContext = isCustomConnectorAutomaticOAuthStateContext(
      context,
    )
      ? context
      : null;
    if (!customOAuthCallbackIssuerMatches(context, query.iss)) {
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
        userId: stored.userId,
        orgId: stored.orgId,
        connectorId: context.connectorId,
      }),
    );
    signal.throwIfAborted();
    const currentCustom = isCurrentOAuthCustomConnector(connector, context);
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
      userFeatureSwitchContext(stored.orgId, stored.userId),
    );
    signal.throwIfAborted();
    const persistence = await set(
      completeCurrentOAuthCallback$,
      {
        request: get(request$).raw,
        state: stored,
        connector,
        context,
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
    if (persistence.getStartedTaskEventId) {
      requestIO().join(
        set(
          publishGetStartedTaskRefresh$,
          persistence.getStartedTaskEventId,
          signal,
        ),
      );
    }
    await set(
      recordConnectorOAuthCompletion$,
      {
        attemptId: stored.id,
        connectionId: persistence.connectionId,
        orgId: stored.orgId,
        userId: stored.userId,
      },
      signal,
    );
    signal.throwIfAborted();
    return connectorResponse(callbackRedirect({ origin, status: "success" }));
  },
);

export const finishBoundCustom$ = command(
  async (
    { set },
    stored: StoredCustomConnectorOAuthState,
    query: ConnectorProviderQuery,
    signal: AbortSignal,
  ): Promise<ConnectorOauthCallbackResult> => {
    const context = parseValidCustomConnectorOAuthState(stored);
    if (context?.providerContext && query.code) {
      const url = await set(
        finishBoundFeishuConnector$,
        stored,
        query.code,
        signal,
      );
      const identity = {
        customConnectorId: stored.customConnectorId,
        nativeAppReturn: connectorHttpsReturn(stored),
      };
      return url.pathname === "/connectors/custom/callback/success"
        ? {
            ...identity,
            status: "success",
            username: url.searchParams.get("username"),
          }
        : {
            ...identity,
            status: "error",
            message:
              url.searchParams.get("message") ??
              "Connector authorization failed",
          };
    }
    const response = await set(
      completeClaimedCustomCallback$,
      stored,
      query,
      signal,
    );
    return callbackResultFromRedirect(response);
  },
);

const callbackOAuth2$ = command(async ({ get, set }, signal: AbortSignal) => {
  const query = get(queryOf(customConnectorOAuth2Contract.callback));
  const redirect = await set(
    boundConnectorRedirect$,
    { target: { kind: "custom" }, query },
    signal,
  );
  if (redirect) {
    return redirect;
  }
  const response = await set(legacyOAuth2Callback$, query, signal);
  signal.throwIfAborted();
  if (query.responseMode !== "json") {
    const nativeReturn = nativeConnectorReturn(response);
    if (nativeReturn) {
      const callbackResult = callbackResultFromRedirect(response);
      const resultUrl =
        connectorNativeDirectCallbackUrl(callbackResult) ??
        connectorCallbackResultUrl("custom", callbackResult);
      const nativeResponse = connectorOAuthRedirectResponse(resultUrl);
      nativeResponse.headers.set("Cache-Control", "no-store");
      nativeResponse.headers.set("Referrer-Policy", "no-referrer");
      clearConnectorOAuthCookies(nativeResponse);
      return nativeResponse;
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
        reverify: "connectorAuthorization",
        missingOrganizationStatus: 401,
        agentAccess: true,
      },
      startOAuth2Inner$,
    ),
    responseTransforms: customConnectorOAuthStartPublicOAuthIosTransforms,
  },
  {
    route: customConnectorOAuth2Contract.callback,
    handler: callbackOAuth2$,
  },
];
