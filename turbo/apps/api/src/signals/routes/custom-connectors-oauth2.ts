import { confirmConnectorAuthorization$ } from "../services/connector-oauth-confirmation.service";
import { finishBoundFeishuConnector$ } from "./feishu-oauth";
import { connectorHttpsReturn } from "../services/connector-native-return";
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
import { request$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import type { StoredCustomConnectorOAuthState } from "../services/connector-oauth-state.service";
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
  mcpAutomaticOAuthIssuerMatches,
} from "../services/mcp-automatic-oauth.service";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import { wakeConnectorRuntimesBestEffort$ } from "../services/connector-runtime-wakeup.service";
import {
  getCustomConnectorById,
  type CustomConnectorRow,
} from "../services/custom-connector.service";
import { settle, tapError } from "../utils";
import type { RouteEntry } from "../route-entry";
import {
  connectorOAuthAccountIds,
  recordConnectorOAuthEvent,
} from "../../lib/connector-oauth-state";
import { env } from "../../lib/env";
import { recordConnectorOAuthCompletion$ } from "../services/connector-oauth-completion.service";
import { connectorConnectionWriteFailureMessage } from "../services/connector-data.service";
import {
  okouMcpOAuthClientMetadata,
  okouMcpOAuthDynamicClientMetadata,
} from "../services/mcp-oauth-client-metadata.service";

const CUSTOM_CONNECTOR_OAUTH_CALLBACK_PATH = "/connectors/custom/callback";

function appOrigin(): string {
  return new URL(env("APP_URL")).origin;
}

function okouOAuthRedirectUri(
  metadata: ReturnType<typeof okouMcpOAuthClientMetadata>,
): string {
  const [redirectUri] = metadata.redirect_uris;
  if (!redirectUri) {
    throw new Error("Okou MCP OAuth callback is unavailable");
  }
  return redirectUri;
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

export const resolveCustomOAuthStart$ = command(
  async (
    { set },
    scope: { orgId: string; userId: string; connectorId: string },
    account: ConnectorAccountMutationIntent,
    signal: AbortSignal,
  ) => {
    const existing = await set(loadCustomOAuthStartDefinition$, scope, signal);
    if (!existing) {
      return notFound("Custom connector not found");
    }
    const managedFeishu = await set(
      resolveManagedFeishuOAuthStart$,
      { ...scope, connector: existing, account },
      signal,
    );
    if (managedFeishu?.response) {
      return managedFeishu.response;
    }
    return { existing, managedFeishu };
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
  const resolved = await set(
    resolveCustomOAuthStart$,
    scope,
    body.data.account,
    signal,
  );
  signal.throwIfAborted();
  if ("status" in resolved) {
    return resolved;
  }
  const { existing, managedFeishu } = resolved;
  const { completion } = body.data;
  if (completion?.mode === "web" && completion.confirmationId) {
    return set(
      confirmConnectorAuthorization$,
      {
        id: completion.confirmationId,
        family: "custom",
        authMethod: "oauth",
        target: {
          customId: existing.id,
          storageVersion: existing.storageVersion,
        },
        account: managedFeishu?.account ?? body.data.account,
      },
      signal,
    );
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
        redirectUri: okouOAuthRedirectUri(okouClientMetadata),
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
    await set(wakeConnectorRuntimesBestEffort$, {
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

function parseCustomGrant(
  stored: StoredCustomConnectorOAuthState,
  issuer: string | undefined,
  request: Request,
) {
  const context = parseValidCustomConnectorOAuthState(stored);
  if (!context) {
    return null;
  }
  if (!isCustomConnectorAutomaticOAuthStateContext(context)) {
    return { kind: "standard", context } as const;
  }
  if (!mcpAutomaticOAuthIssuerMatches(context, issuer)) {
    return null;
  }
  const metadata = okouMcpOAuthClientMetadata(request);
  if (
    !stored.codeVerifier ||
    stored.redirectUri !== okouOAuthRedirectUri(metadata)
  ) {
    return null;
  }
  return {
    kind: "automatic",
    context,
    codeVerifier: stored.codeVerifier,
    cimdClientId: metadata.client_id,
    iss: issuer,
  } as const;
}

type CustomGrant = NonNullable<ReturnType<typeof parseCustomGrant>>;

interface CustomCallback {
  readonly stored: StoredCustomConnectorOAuthState;
  readonly grant: CustomGrant;
  readonly code: string;
}

function currentCustomGrant(
  grant: CustomGrant,
  connector: CustomConnectorRow | null,
) {
  if (
    !connector ||
    !customConnectorOAuthStateMatchesDefinition(grant.context, connector)
  ) {
    return null;
  }
  if (grant.kind === "automatic") {
    return connector.kind === "mcp" &&
      connector.authMode === "automatic" &&
      connector.oauthConfig === null &&
      mcpAutomaticOAuthResourceMatchesEndpoint(
        grant.context.resource,
        connector.endpoint,
      )
      ? { ...grant, connector }
      : null;
  }
  return connector.authMode === "oauth" && connector.oauthConfig
    ? { ...grant, connector, config: connector.oauthConfig }
    : null;
}

// Resolve the live definition and credentials after the claim. The stored
// context alone cannot establish that the connector is still configured.
const prepareCustomExchange$ = command(
  async ({ get }, { stored, grant }: CustomCallback, signal: AbortSignal) => {
    const connector = await get(
      getCustomConnectorById({
        userId: stored.userId,
        orgId: stored.orgId,
        connectorId: grant.context.connectorId,
      }),
    );
    signal.throwIfAborted();
    const current = currentCustomGrant(grant, connector);
    if (!current) {
      return {
        kind: "error",
        message:
          "Custom connector OAuth configuration changed - please try again",
      } as const;
    }
    const featureContext = await get(
      userFeatureSwitchContext(stored.orgId, stored.userId),
    );
    signal.throwIfAborted();
    if (current.kind === "automatic") {
      return { ...current, featureContext };
    }
    if (current.config.providerAdapter !== "standard") {
      return {
        kind: "error",
        message: "OAuth callback was sent to the wrong connector endpoint",
      } as const;
    }
    const credentials = await tapError(
      decryptCustomConnectorOAuth2Credentials(
        current.connector,
        featureContext,
      ),
    );
    signal.throwIfAborted();
    if (!credentials) {
      return {
        kind: "error",
        message: "Could not read OAuth client credentials",
      } as const;
    }
    return {
      ...current,
      featureContext,
      clientSecret: credentials.clientSecret,
    };
  },
);

const completeCurrentOAuthCallback$ = command(
  async (
    { set },
    callback: CustomCallback,
    signal: AbortSignal,
  ): Promise<CustomOAuthPersistenceResult> => {
    const grant = await set(prepareCustomExchange$, callback, signal);
    if (grant.kind === "error") {
      return { ok: false, message: grant.message };
    }
    const { connector, featureContext } = grant;
    const { stored, code } = callback;
    const automatic = grant.kind === "automatic" ? grant.context : null;
    const completed = await settle(
      (async () => {
        const network = set(
          prepareCustomConnectorNetworkFetch$,
          { connector },
          signal,
        );
        const exchange = {
          fetchFn: network.fetch,
          code,
          redirectUri: stored.redirectUri,
        };
        recordConnectorOAuthEvent({
          phase: "exchange",
          family: automatic ? "custom-automatic" : "custom",
        });
        const token =
          grant.kind === "automatic"
            ? await set(
                exchangeCustomConnectorAutomaticOAuthCode$,
                {
                  ...exchange,
                  context: grant.context,
                  cimdClientId: grant.cimdClientId,
                  iss: grant.iss,
                  codeVerifier: grant.codeVerifier,
                  featureContext,
                },
                signal,
              )
            : await exchangeStandardCustomConnectorOAuth2Code(
                {
                  ...exchange,
                  config: grant.config,
                  clientSecret: grant.clientSecret,
                  codeVerifier: stored.codeVerifier,
                },
                signal,
              );
        signal.throwIfAborted();
        return await set(
          persistCustomConnectorOAuth2Connection$,
          {
            orgId: stored.orgId,
            userId: stored.userId,
            connectorId: connector.id,
            storageVersion: connector.storageVersion,
            definitionUpdatedAt: connector.updatedAt,
            token: effectiveInitialToken(token, stored.authorizationUrl),
            featureContext,
            account: stored.accountMutation,
            insertConnectionId: connectorOAuthAccountIds(
              "custom",
              stored.accountMutation,
              stored.id,
            ).reservedId,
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

export function parseBoundCustomReturn(
  stored: StoredCustomConnectorOAuthState,
  query: ConnectorProviderQuery,
  request: Request,
) {
  const grant = parseCustomGrant(stored, query.iss, request);
  if (!grant) {
    return null;
  }
  if (grant.kind === "standard") {
    const managed = grant.context.providerContext;
    if (managed) {
      if (
        managed.completionTarget !== "custom" ||
        (stored.redirectUri !== feishuAppCallbackUrl("feishu") &&
          stored.redirectUri !== feishuAppCallbackUrl("lark"))
      ) {
        return null;
      }
    } else if (
      stored.redirectUri !==
      new URL(CUSTOM_CONNECTOR_OAUTH_CALLBACK_PATH, appOrigin()).toString()
    ) {
      return null;
    }
  }
  if (query.error) {
    return { kind: "cancelled", grant } as const;
  }
  return query.code
    ? ({ kind: "custom", stored, grant, code: query.code } as const)
    : null;
}

export const finishBoundCustom$ = command(
  async (
    { set },
    callback: CustomCallback,
    signal: AbortSignal,
  ): Promise<ConnectorOauthCallbackResult> => {
    const { stored, grant, code } = callback;
    const { context } = grant;
    const identity = {
      customConnectorId: stored.customConnectorId,
      nativeAppReturn: connectorHttpsReturn(stored),
    };
    if (context.providerContext) {
      const result = await set(
        finishBoundFeishuConnector$,
        stored,
        { ...context, providerContext: context.providerContext },
        code,
        signal,
      );
      return { ...identity, ...result };
    }
    const persistence = await set(
      completeCurrentOAuthCallback$,
      callback,
      signal,
    );
    signal.throwIfAborted();
    if (!persistence.ok) {
      return { ...identity, status: "error", message: persistence.message };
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
    return { ...identity, status: "success", username: null };
  },
);

const callbackOAuth2$ = command(({ get, set }, signal: AbortSignal) => {
  const query = get(queryOf(customConnectorOAuth2Contract.callback));
  return set(
    boundConnectorRedirect$,
    { target: { kind: "custom" }, query },
    signal,
  );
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
