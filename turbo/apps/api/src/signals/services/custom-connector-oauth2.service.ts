import { bindConnectionAction$ } from "./chat-action-binding";
import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import { customConnectorVisibleTo } from "./custom-connector-access";
import { connectorAccountAuditSql } from "./audit-event-sql";
import type { ConnectorNativeCallback } from "@okouai/api-contracts/validators/connectors";
import {
  connectorStartUrl$,
  connectorHttpsReturnState,
  connectorHttpsCallbackUrl,
} from "./connector-native-return";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { customOAuthConnectionPublicationSql } from "./custom-oauth-connection-publication";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { feishuPlatformFromTokenUrl } from "@okouai/core/feishu-platform";
import { Buffer } from "node:buffer";
import { createHash, randomBytes, randomUUID } from "node:crypto";

import { command } from "ccstate";
import {
  and,
  count,
  eq,
  exists,
  gte,
  inArray,
  sql,
  type SQL,
} from "drizzle-orm";
import {
  array,
  boolean,
  literal,
  number,
  object,
  string,
  union,
  uuid,
  enum as zEnum,
  never as zNever,
  url as zUrl,
  type infer as zInfer,
} from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { mcpOAuthScopeListSchema } from "@okouai/api-contracts/contracts/mcp-connectors";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { prepareCustomConnectorNetworkFetch$ } from "./custom-connector-network-authority.service";
import { customConnectorNetworkPublicationCondition } from "./custom-connector-network-publication";
import type {
  FetchLike,
  OAuthClientMetadata,
} from "@modelcontextprotocol/client";
import {
  isIntegrationManagedCustomConnector,
  isIntegrationManagedCustomConnectorProviderAdapter,
  type CustomConnectorOAuthProviderAdapter,
} from "@okouai/api-contracts/contracts/custom-connectors";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  isOAuthProviderHttpError,
  OAuthProviderHttpError,
} from "@okouai/connectors/auth-providers/oauth/error";
import { connectors } from "@okouai/db/runtime/connector";
import { customConnectorAccountOauthBindings } from "@okouai/db/schema/custom-connector-account-oauth-binding";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorDcrRegistrations } from "@okouai/db/schema/org-custom-connector-dcr-registration";
import { secrets } from "@okouai/db/schema/secret";

import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { env } from "../../lib/env";
import {
  TEAMS_FILE_SCOPES,
  TEAMS_TOKEN_URL,
  teamsFileGrantedScopes,
} from "./teams-file-connector";
import { nowDate } from "../../lib/time";
import {
  connectorOAuthAccountIds,
  connectorOAuthStateExpiresAt,
  generateConnectorOAuthState,
} from "../../lib/connector-oauth-state";
import {
  safeJsonParse,
  settle,
  settleIncludingAbort,
  throwIfAbort,
} from "../utils";
import { connectorCredentialStatusForAccess } from "./connector-credential-status.service";
import { CustomConnectorNetworkError } from "./custom-connector-network-error";
import {
  McpOAuthUnattributedResponseError,
  McpOAuthUnsafeUrlError,
} from "./mcp-oauth-safe-fetch.service";
import { db$, writeDb$ } from "../external/db";
import {
  exchangeFeishuOAuthCode,
  FeishuOAuthTokenError,
  loadFeishuMinutesOAuthScopes$,
  refreshFeishuOAuthToken,
} from "../external/feishu-client";
import {
  decryptStoredSecretValue,
  encryptStoredSecretValue,
} from "./crypto.utils";
import {
  CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_SECRET_NAME,
  CUSTOM_CONNECTOR_OAUTH_ID_TOKEN_SECRET_NAME,
  CUSTOM_CONNECTOR_OAUTH_REFRESH_TOKEN_SECRET_NAME,
  connectorConnectionMutationFailure,
  getCustomConnectorById,
  customConnectorRuntimeDefinitionReadPlan,
  normaliseCustomConnectorRow,
  integrationManagedCustomConnectorMutationForbidden,
  serialiseCustomConnector,
  type CustomConnectorOAuthConfigRow,
  type CustomConnectorRow,
} from "./custom-connector.service";
import type { StoredCustomConnectorOAuthState } from "./connector-oauth-state.service";
import {
  type ConnectorConnectionMutationResolution,
  existingConnectorConnectionSelection,
  resolveConnectorConnectionMutation$,
  type ConnectorConnectionWriteArgs,
} from "./connector-connection-write.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import { wakeConnectorRuntimesBestEffort$ } from "./connector-runtime-wakeup.service";
import {
  publishCustomConnectorChanged$,
  type CapturedConnectorClientInvalidationAbort,
} from "./connector-client-invalidation.service";
import {
  customConnectorAutomaticOAuthErrorCode,
  prepareCustomConnectorAutomaticOAuthAuthorization$,
  prepareCustomConnectorAutomaticOAuthReauthorization$,
  refreshCustomConnectorAutomaticOAuthToken$,
  customConnectorAutomaticOAuthBindingReadPlan,
  customConnectorAutomaticOAuthBindingFromRow,
  retireCustomConnectorDcrRegistrationSql,
  type CustomConnectorAutomaticOAuthBinding,
  type CustomConnectorCanonicalAutomaticOAuthStateContext as PreparedCustomConnectorAutomaticOAuthStateContext,
} from "./custom-connector-automatic-oauth.service";
import {
  McpAutomaticOAuthError,
  isAutomaticOAuthInvalidClient,
  isAutomaticOAuthInvalidGrant,
} from "./mcp-automatic-oauth.service";
import {
  discoverStaticCustomOAuthUserInfo,
  resolveRefreshedOAuthIdentity,
  type McpAutomaticOAuthUserInfo,
} from "./mcp-oauth-identity.service";
import { configuredOkouMcpOAuthClientMetadata } from "./mcp-oauth-client-metadata.service";
import {
  automaticNoAuthPublicationSql,
  customConnectorOAuthStartResultSchema,
  customConnectorOAuthStartSql,
  customConnectorOAuthConnectionReadPlan,
  customConnectorRefreshReconnectCondition,
  storedRefreshTokenCondition,
  type CustomConnectorOAuthConnectionReadIdentity,
} from "./custom-connector-oauth-write.service";

const TOKEN_REFRESH_LEEWAY_MS = 60 * 1000;

const oauthHttpsUrlSchema = zUrl().refine((value) => {
  return new URL(value).protocol === "https:";
});

const customConnectorCustomOAuthProviderContextSchema = object({
  provider: literal("feishu"),
  completionTarget: zEnum(["custom", "feishu"]),
  installationId: uuid().optional(),
  expectedOpenId: string().min(1).optional(),
}).strict();

const customConnectorCustomOAuthStateContextSchema = object({
  version: literal(2),
  authMode: literal("oauth"),
  connectorId: uuid(),
  storageVersion: number().int().positive(),
  providerContext: customConnectorCustomOAuthProviderContextSchema.optional(),
}).strict();

export type CustomConnectorCustomOAuthStateContext = zInfer<
  typeof customConnectorCustomOAuthStateContextSchema
>;

const customConnectorAutomaticOAuthStateContextCoreSchema = object({
  connectorId: uuid(),
  storageVersion: number().int().positive(),
  issuer: oauthHttpsUrlSchema,
  resource: oauthHttpsUrlSchema,
  resourceMetadataUrl: oauthHttpsUrlSchema.nullable(),
  authorizationEndpoint: oauthHttpsUrlSchema,
  tokenEndpoint: oauthHttpsUrlSchema,
  authorizationResponseIssParameterSupported: boolean(),
  clientId: string().min(1),
  tokenEndpointAuthMethod: zEnum([
    "none",
    "client_secret_basic",
    "client_secret_post",
  ]),
  providerContext: zNever().optional(),
});

const customConnectorAutomaticOAuthStateContextBaseSchema =
  customConnectorAutomaticOAuthStateContextCoreSchema.extend({
    version: literal(2),
    authMode: literal("automatic"),
  });

const customConnectorAutomaticOAuthStateContextSchema = union([
  customConnectorAutomaticOAuthStateContextBaseSchema
    .extend({
      registrationMethod: literal("cimd"),
      dcrRegistrationId: zNever().optional(),
    })
    .strict(),
  customConnectorAutomaticOAuthStateContextBaseSchema
    .extend({
      registrationMethod: literal("dcr"),
      dcrRegistrationId: uuid(),
    })
    .strict(),
]);

const customConnectorOAuthStateContextSchema = union([
  customConnectorCustomOAuthStateContextSchema,
  customConnectorAutomaticOAuthStateContextSchema,
]);

type CustomConnectorOAuthStateContext = zInfer<
  typeof customConnectorOAuthStateContextSchema
>;

type CustomConnectorAutomaticOAuthStateContext = zInfer<
  typeof customConnectorAutomaticOAuthStateContextSchema
>;

export function isCustomConnectorCustomOAuthStateContext(
  context: CustomConnectorOAuthStateContext,
): context is CustomConnectorCustomOAuthStateContext {
  return context.authMode === "oauth";
}

export function isCustomConnectorAutomaticOAuthStateContext(
  context: CustomConnectorOAuthStateContext,
): context is CustomConnectorAutomaticOAuthStateContext {
  return context.authMode === "automatic";
}

export type CustomConnectorOAuthTokenResponseErrorCode =
  "invalid_response" | "invalid_access_token" | "invalid_expires_in";

export class CustomConnectorOAuthTokenResponseError extends Error {
  readonly code: CustomConnectorOAuthTokenResponseErrorCode;

  constructor(
    code: CustomConnectorOAuthTokenResponseErrorCode,
    message: string,
  ) {
    super(message);
    this.name = "CustomConnectorOAuthTokenResponseError";
    this.code = code;
  }
}

const oauthTokenResponseSchema = object({
  access_token: string().min(1),
  refresh_token: string().nullable().optional(),
  id_token: string().nullable().optional(),
  token_type: string().nullable().optional(),
  expires_in: union([number(), string()]).nullable().optional(),
  scope: string().nullable().optional(),
});

const oauthTokenErrorResponseSchema = object({
  error: string().min(1).optional(),
  error_subtype: string().min(1).optional(),
});

export interface CustomConnectorOAuthTokenResult {
  readonly accessToken: string;
  readonly refreshToken: string | null;
  readonly idToken: string | null;
  readonly expiresAt: Date | null;
  readonly scopes: readonly string[] | null;
  readonly userInfo?: McpAutomaticOAuthUserInfo | null;
}

interface OAuthClientCredentials {
  readonly clientId: string;
  readonly clientSecret: string | null;
}

interface PublicHttpsResponse {
  readonly status: number;
  readonly contentType: string;
  readonly body: string;
}

function tokenResponseData(response: PublicHttpsResponse): unknown {
  if (
    response.contentType.toLowerCase().includes("json") ||
    response.body.trimStart().startsWith("{")
  ) {
    return safeJsonParse(response.body);
  }
  return Object.fromEntries(new URLSearchParams(response.body));
}

function normalizeOptionalTokenString(
  value: string | null | undefined,
): string | null {
  if (value === undefined || value === null || value.trim().length === 0) {
    return null;
  }
  return value;
}

function expiresInSeconds(
  value: number | string | null | undefined,
): number | null {
  if (value === undefined || value === null) {
    return null;
  }
  if (typeof value === "string" && value.trim().length === 0) {
    return null;
  }
  const seconds = typeof value === "number" ? value : Number(value.trim());
  if (!Number.isFinite(seconds) || seconds < 0) {
    throw new CustomConnectorOAuthTokenResponseError(
      "invalid_expires_in",
      "OAuth token response has an invalid expires_in value",
    );
  }
  return seconds;
}

function hasHttpHeaderControlCharacter(value: string): boolean {
  for (let index = 0; index < value.length; index += 1) {
    const codeUnit = value.charCodeAt(index);
    if (codeUnit <= 0x1f || codeUnit === 0x7f) {
      return true;
    }
  }
  return false;
}

function oauthScopeTokens(scope: string): readonly string[] {
  return scope.trim().split(/\s+/u).filter(Boolean);
}

function normalizeOAuthScopes(
  scope: string | null | undefined,
): readonly string[] | null {
  if (scope === undefined || scope === null) {
    return null;
  }
  const trimmed = scope.trim();
  return trimmed.length === 0 ? null : oauthScopeTokens(trimmed);
}

function customConnectorOAuth2AuthorizationScopes(
  authorizationUrl: string | null,
): readonly string[] {
  if (!authorizationUrl) {
    throw new Error("Custom connector OAuth state has no authorization URL");
  }
  const scope = new URL(authorizationUrl).searchParams.get("scope");
  return scope ? oauthScopeTokens(scope) : [];
}

export function customConnectorOAuth2EffectiveInitialToken(
  token: CustomConnectorOAuthTokenResult,
  authorizationUrl: string | null,
): CustomConnectorOAuthTokenResult {
  return token.scopes === null
    ? {
        ...token,
        scopes: customConnectorOAuth2AuthorizationScopes(authorizationUrl),
      }
    : token;
}

function tokenResult(
  response: PublicHttpsResponse,
): CustomConnectorOAuthTokenResult {
  if (response.status < 200 || response.status >= 300) {
    const parsed = oauthTokenErrorResponseSchema.safeParse(
      tokenResponseData(response),
    );
    throw new OAuthProviderHttpError(
      `Custom connector OAuth token request failed with status ${response.status}`,
      response.status,
      parsed.success ? parsed.data.error : undefined,
      parsed.success ? parsed.data.error_subtype : undefined,
    );
  }
  const parsed = oauthTokenResponseSchema.safeParse(
    tokenResponseData(response),
  );
  if (!parsed.success) {
    throw new CustomConnectorOAuthTokenResponseError(
      "invalid_response",
      "OAuth token response is invalid",
    );
  }
  if (hasHttpHeaderControlCharacter(parsed.data.access_token)) {
    throw new CustomConnectorOAuthTokenResponseError(
      "invalid_access_token",
      "OAuth token response contains an invalid access token",
    );
  }
  const expiresIn = expiresInSeconds(parsed.data.expires_in);
  return {
    accessToken: parsed.data.access_token,
    refreshToken: normalizeOptionalTokenString(parsed.data.refresh_token),
    idToken: normalizeOptionalTokenString(parsed.data.id_token),
    expiresAt:
      expiresIn === null
        ? null
        : new Date(nowDate().getTime() + expiresIn * 1000),
    scopes: normalizeOAuthScopes(parsed.data.scope),
  };
}

function tokenRequestAuthentication(args: {
  readonly config: CustomConnectorOAuthConfigRow;
  readonly clientSecret: string | null;
  readonly form: URLSearchParams;
}): string | undefined {
  if (args.config.tokenEndpointAuthMethod === "none") {
    args.form.set("client_id", args.config.clientId);
    return undefined;
  }
  if (args.clientSecret === null) {
    throw new Error(
      "OAuth client secret is required for confidential client authentication",
    );
  }
  if (args.config.tokenEndpointAuthMethod === "client_secret_post") {
    args.form.set("client_id", args.config.clientId);
    args.form.set("client_secret", args.clientSecret);
    return undefined;
  }
  return `Basic ${Buffer.from(
    `${args.config.clientId}:${args.clientSecret}`,
    "utf8",
  ).toString("base64")}`;
}

async function requestToken(
  args: {
    readonly fetchFn: FetchLike;
    readonly config: CustomConnectorOAuthConfigRow;
    readonly clientSecret: string | null;
    readonly form: URLSearchParams;
  },
  signal: AbortSignal,
): Promise<CustomConnectorOAuthTokenResult> {
  const authorization = tokenRequestAuthentication(args);
  const result = await settle(
    accept(
      args.fetchFn(args.config.tokenUrl, {
        method: "POST",
        headers: {
          accept: "application/json",
          "content-type": "application/x-www-form-urlencoded",
          ...(authorization ? { authorization } : {}),
        },
        body: args.form,
        signal,
      }),
      [200],
    ),
    signal,
  );
  let fetched: Response;
  if (result.ok) {
    fetched = result.value;
  } else if (
    result.error instanceof HttpStatusError &&
    result.error.status >= 300
  ) {
    fetched = result.error.response;
  } else if (
    result.error instanceof McpOAuthUnsafeUrlError ||
    result.error instanceof McpOAuthUnattributedResponseError ||
    result.error instanceof CustomConnectorNetworkError
  ) {
    throw result.error;
  } else {
    throw new CustomConnectorOAuthTokenTransportError(result.error);
  }
  const response: PublicHttpsResponse = {
    status: fetched.status,
    contentType: fetched.headers.get("content-type") ?? "",
    body: await fetched.text(),
  };
  signal.throwIfAborted();
  return tokenResult(response);
}

function feishuOAuthTokenResult(token: {
  readonly accessToken: string;
  readonly refreshToken: string | null;
  readonly expiresInSeconds: number;
}): CustomConnectorOAuthTokenResult {
  if (hasHttpHeaderControlCharacter(token.accessToken)) {
    throw new Error("OAuth token response contains an invalid access token");
  }
  if (!Number.isFinite(token.expiresInSeconds) || token.expiresInSeconds < 0) {
    throw new Error("OAuth token response has an invalid expires_in value");
  }
  return {
    accessToken: token.accessToken,
    refreshToken: token.refreshToken,
    idToken: null,
    expiresAt: new Date(nowDate().getTime() + token.expiresInSeconds * 1000),
    scopes: null,
  };
}

function throwCustomConnectorFeishuOAuthError(error: unknown): never {
  if (!(error instanceof FeishuOAuthTokenError)) {
    throw error;
  }
  const invalidGrantCodes = new Set([
    20_008, 20_009, 20_010, 20_024, 20_026, 20_037, 20_048, 20_064, 20_066,
    20_069, 20_073, 20_074,
  ]);
  throw new OAuthProviderHttpError(
    error.message,
    error.routeStatus,
    invalidGrantCodes.has(error.code) ? "invalid_grant" : error.oauthError,
  );
}

async function runFeishuOAuthTokenRequest(
  task: Promise<{
    readonly accessToken: string;
    readonly refreshToken: string | null;
    readonly expiresInSeconds: number;
  }>,
  signal: AbortSignal,
): Promise<CustomConnectorOAuthTokenResult> {
  const result = await settle(task, signal);
  if (!result.ok) {
    throwCustomConnectorFeishuOAuthError(result.error);
  }
  return feishuOAuthTokenResult(result.value);
}

export async function exchangeCustomConnectorFeishuOAuthCode(
  args: Parameters<typeof exchangeFeishuOAuthCode>[0],
  signal: AbortSignal,
): Promise<CustomConnectorOAuthTokenResult> {
  return await runFeishuOAuthTokenRequest(
    exchangeFeishuOAuthCode(args, signal),
    signal,
  );
}

async function requestAndEnrichStaticCustomOAuthToken(
  args: {
    readonly fetchFn: FetchLike;
    readonly config: CustomConnectorOAuthConfigRow;
    readonly clientSecret: string | null;
    readonly form: URLSearchParams;
    readonly boundedForRefresh?: boolean;
  },
  signal: AbortSignal,
): Promise<CustomConnectorOAuthTokenResult> {
  const token = await requestToken(args, signal);
  return {
    ...token,
    userInfo: await discoverStaticCustomOAuthUserInfo(
      {
        authorizationEndpoint: args.config.authorizationUrl,
        tokenEndpoint: args.config.tokenUrl,
        clientId: args.config.clientId,
        accessToken: token.accessToken,
        idToken: token.idToken,
        fetchFn: args.fetchFn,
        boundedForRefresh: args.boundedForRefresh,
      },
      signal,
    ),
  };
}

function applyStaticOAuthTokenResource(
  form: URLSearchParams,
  config: CustomConnectorOAuthConfigRow,
): void {
  const resource = config.authorizationParams.resource;
  if (resource) {
    form.set("resource", resource);
  }
}

export async function exchangeStandardCustomConnectorOAuth2Code(
  args: {
    readonly fetchFn: FetchLike;
    readonly config: CustomConnectorOAuthConfigRow;
    readonly clientSecret: string | null;
    readonly code: string;
    readonly codeVerifier: string | null;
    readonly redirectUri: string;
  },
  signal: AbortSignal,
): Promise<CustomConnectorOAuthTokenResult> {
  const form = new URLSearchParams({
    grant_type: "authorization_code",
    code: args.code,
    redirect_uri: args.redirectUri,
  });
  if (args.codeVerifier) {
    form.set("code_verifier", args.codeVerifier);
  }
  applyStaticOAuthTokenResource(form, args.config);
  return await requestAndEnrichStaticCustomOAuthToken(
    { ...args, form },
    signal,
  );
}

async function refreshCustomConnectorOAuth2Token(
  args: {
    readonly fetchFn: FetchLike;
    readonly config: CustomConnectorOAuthConfigRow;
    readonly clientSecret: string | null;
    readonly refreshToken: string;
  },
  signal: AbortSignal,
): Promise<CustomConnectorOAuthTokenResult> {
  if (args.config.providerAdapter === "feishu") {
    if (args.clientSecret === null) {
      throw new Error("Feishu OAuth client secret is missing");
    }
    return await runFeishuOAuthTokenRequest(
      refreshFeishuOAuthToken(
        {
          appId: args.config.clientId,
          platform: feishuPlatformFromTokenUrl(args.config.tokenUrl),
          appSecret: args.clientSecret,
          refreshToken: args.refreshToken,
        },
        signal,
      ),
      signal,
    );
  }
  const form = new URLSearchParams({
    grant_type: "refresh_token",
    refresh_token: args.refreshToken,
  });
  if (args.config.providerAdapter === "teams") {
    form.set("scope", TEAMS_FILE_SCOPES.join(" "));
    return await requestToken({ ...args, form }, signal);
  }
  applyStaticOAuthTokenResource(form, args.config);
  return await requestAndEnrichStaticCustomOAuthToken(
    { ...args, form, boundedForRefresh: true },
    signal,
  );
}

function createPkceVerifier(): string {
  return randomBytes(32).toString("base64url");
}

function pkceChallenge(verifier: string): string {
  return createHash("sha256").update(verifier).digest("base64url");
}

function buildCustomConnectorOAuth2AuthorizationUrl(args: {
  readonly config: CustomConnectorOAuthConfigRow;
  readonly redirectUri: string;
  readonly state: string;
  readonly codeVerifier: string | null;
  readonly scopes?: readonly string[];
}): string {
  const url = new URL(args.config.authorizationUrl);
  for (const [name, value] of Object.entries(args.config.authorizationParams)) {
    url.searchParams.set(name, value);
  }
  url.searchParams.set("response_type", "code");
  url.searchParams.set("client_id", args.config.clientId);
  url.searchParams.set("redirect_uri", args.redirectUri);
  url.searchParams.set("state", args.state);
  const scopes = args.scopes ?? args.config.scopes;
  if (scopes.length > 0) {
    url.searchParams.set("scope", scopes.join(" "));
  } else {
    url.searchParams.delete("scope");
  }
  if (args.codeVerifier) {
    url.searchParams.set("code_challenge", pkceChallenge(args.codeVerifier));
    url.searchParams.set("code_challenge_method", "S256");
  }
  return url.toString();
}

function isCustomOAuthConnector(
  connector: CustomConnectorRow,
): connector is CustomConnectorRow & {
  readonly authMode: "oauth";
  readonly oauthConfig: CustomConnectorOAuthConfigRow;
} {
  return connector.authMode === "oauth" && connector.oauthConfig !== null;
}

function isAutomaticOAuthConnector(
  connector: CustomConnectorRow,
): connector is CustomConnectorRow & {
  readonly kind: "mcp";
  readonly authMode: "automatic";
  readonly oauthConfig: null;
} {
  return (
    connector.kind === "mcp" &&
    connector.authMode === "automatic" &&
    connector.oauthConfig === null
  );
}

interface AutomaticOAuthClientPresentation {
  readonly redirectUri: string;
  readonly cimdClientId: string;
  readonly dcrClientMetadata: OAuthClientMetadata;
}

interface FeishuOAuthStartContext {
  readonly installationId: string;
  readonly expectedOpenId?: string;
  readonly completionTarget: "custom" | "feishu";
}

interface StartCustomConnectorOAuth2Args {
  readonly completionBinding?: ConnectorOAuthBinding;
  readonly nativeCallback?: ConnectorNativeCallback;
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly redirectUri: string;
  readonly automaticOAuthClient?: AutomaticOAuthClientPresentation;
  readonly account: ConnectorAccountMutationIntent;
  readonly feishuContext?: FeishuOAuthStartContext;
}

type OAuthStartSource =
  | {
      readonly connector: CustomConnectorRow;
      readonly feishuContext?: never;
      readonly completionBinding: ConnectorOAuthBinding;
    }
  | {
      readonly feishuContext: FeishuOAuthStartContext & {
        readonly completionTarget: "custom";
      };
      readonly completionBinding: ConnectorOAuthBinding;
    }
  | {
      readonly feishuContext: FeishuOAuthStartContext & {
        readonly completionTarget: "feishu";
      };
      readonly completionBinding?: never;
    };

type PreparedOAuthStart = {
  readonly redirectUri: string;
  readonly state: string;
  readonly authorizationUrl: string;
  readonly codeVerifier: string | null;
  readonly oauthRequestedScopes: string | null;
} & (
  | {
      readonly authMode: "oauth";
      readonly context: CustomConnectorCustomOAuthStateContext;
    }
  | {
      readonly authMode: "automatic";
      readonly context: PreparedCustomConnectorAutomaticOAuthStateContext;
    }
);

function automaticOAuthErrorResponse<Status extends 400 | 409>(
  error: unknown,
  nonTemporary: { readonly status: Status; readonly message: string },
) {
  if (!(error instanceof McpAutomaticOAuthError)) {
    throw error;
  }
  const code = customConnectorAutomaticOAuthErrorCode(error);
  return error.kind === "temporary" ||
    error.kind === "network" ||
    error.kind === "unknown"
    ? {
        status: 502 as const,
        body: {
          error: {
            code,
            message:
              error.kind === "temporary"
                ? "The MCP OAuth provider is temporarily unavailable. Try again later."
                : error.message,
          },
        },
      }
    : {
        status: nonTemporary.status,
        body: {
          error: {
            code,
            message: nonTemporary.message,
          },
        },
      };
}

function prepareCustomOAuthStart(
  connector: CustomConnectorRow & {
    readonly authMode: "oauth";
    readonly oauthConfig: CustomConnectorOAuthConfigRow;
  },
  args: StartCustomConnectorOAuth2Args,
  additionalScopes: readonly string[],
): Extract<PreparedOAuthStart, { readonly authMode: "oauth" }> {
  const state = connectorHttpsReturnState({
    state: generateConnectorOAuthState(),
    nativeCallback: args.nativeCallback,
  });
  const codeVerifier =
    connector.oauthConfig.pkceMethod === "S256" ? createPkceVerifier() : null;
  return {
    authMode: "oauth",
    redirectUri: args.redirectUri,
    state,
    authorizationUrl: buildCustomConnectorOAuth2AuthorizationUrl({
      config: connector.oauthConfig,
      scopes: [...connector.oauthConfig.scopes, ...additionalScopes],
      redirectUri: args.redirectUri,
      state,
      codeVerifier,
    }),
    codeVerifier,
    oauthRequestedScopes: null,
    context: {
      version: 2,
      authMode: "oauth",
      connectorId: connector.id,
      storageVersion: connector.storageVersion,
      ...(connector.oauthConfig.providerAdapter === "feishu" &&
      args.feishuContext
        ? {
            providerContext: {
              provider: "feishu" as const,
              ...args.feishuContext,
            },
          }
        : {}),
    },
  };
}

const loadVerifiedCustomConnectorOAuthContract$ = command(
  async (
    { get, set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly connectorId: string;
      readonly storageVersion: number;
      readonly authMode: "oauth" | "automatic";
      readonly dbMode: "read" | "write";
      readonly lockForUpdate?: boolean;
    },
  ): Promise<{
    readonly providerAdapter: CustomConnectorOAuthProviderAdapter | null;
  }> => {
    const db = args.dbMode === "write" ? set(writeDb$) : get(db$);
    const query = db
      .select({
        authMode: orgCustomConnectors.authMode,
        storageVersion: orgCustomConnectors.storageVersion,
        providerAdapter: orgCustomConnectorOauthConfigs.providerAdapter,
      })
      .from(orgCustomConnectors)
      .leftJoin(
        orgCustomConnectorOauthConfigs,
        and(
          eq(
            orgCustomConnectorOauthConfigs.connectorId,
            orgCustomConnectors.id,
          ),
          eq(orgCustomConnectorOauthConfigs.orgId, orgCustomConnectors.orgId),
        ),
      )
      .where(
        and(
          eq(orgCustomConnectors.id, args.connectorId),
          eq(orgCustomConnectors.orgId, args.orgId),
          customConnectorVisibleTo(args.userId),
        ),
      );
    const [definition] = await (
      args.lockForUpdate
        ? query.for("update", { of: orgCustomConnectors })
        : query
    ).limit(1);
    if (
      !definition ||
      definition.authMode !== args.authMode ||
      definition.storageVersion !== args.storageVersion
    ) {
      throw new Error(
        "Custom connector credential contract changed during OAuth connection",
      );
    }
    return { providerAdapter: definition.providerAdapter };
  },
);

const readAutomaticOAuthStartPreflight$ = command(
  async (
    { get, set },
    args: Pick<
      StartCustomConnectorOAuth2Args,
      "orgId" | "userId" | "account"
    > & {
      readonly connectorId: string;
      readonly storageVersion: number;
    },
  ) => {
    await set(loadVerifiedCustomConnectorOAuthContract$, {
      ...args,
      authMode: "automatic",
      dbMode: "read",
      lockForUpdate: true,
    });
    // The definition lock ends with its statement. Keep the account probe
    // separate so its snapshot follows any wait on that definition row.
    if (args.account.intent === "reconnect") {
      const [existing] = await get(db$)
        .select(existingConnectorConnectionSelection())
        .from(connectors)
        .where(
          and(
            eq(connectors.id, args.account.connectionId),
            eq(connectors.orgId, args.orgId),
            eq(connectors.userId, args.userId),
            eq(connectors.customConnectorId, args.connectorId),
          ),
        )
        .limit(1);
      return existing
        ? {
            kind: "ready" as const,
            hasOAuthAccount: existing.authMethod === "oauth",
          }
        : { kind: "missing" as const };
    }
    // Add allows siblings and has no external-ID match. Still execute the
    // original bounded read and decode every selected field before proceeding.
    await get(db$)
      .select(existingConnectorConnectionSelection())
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          eq(connectors.customConnectorId, args.connectorId),
        ),
      )
      .orderBy(connectors.id)
      .limit(2);
    return { kind: "ready" as const, hasOAuthAccount: false };
  },
);

const prepareAutomaticOAuthStart$ = command(
  async (
    { set },
    context: {
      readonly connector: CustomConnectorRow & {
        readonly kind: "mcp";
        readonly authMode: "automatic";
        readonly oauthConfig: null;
      };
      readonly args: StartCustomConnectorOAuth2Args;
      readonly featureContext: FeatureSwitchContext;
      readonly client: AutomaticOAuthClientPresentation;
      readonly network: {
        readonly fetch: FetchLike;
      };
    },
    signal: AbortSignal,
  ) => {
    const { connector, args, featureContext, client } = context;
    // Finish both reads before checking cancellation, as the former preflight did.
    const preflight = await set(readAutomaticOAuthStartPreflight$, {
      orgId: args.orgId,
      userId: args.userId,
      account: args.account,
      connectorId: connector.id,
      storageVersion: connector.storageVersion,
    });
    signal.throwIfAborted();
    if (preflight.kind !== "ready") {
      return {
        ok: false as const,
        response: connectorConnectionMutationFailure(preflight),
      };
    }
    const state = connectorHttpsReturnState({
      state: generateConnectorOAuthState(),
      nativeCallback: args.nativeCallback,
    });
    const automatic = await settle(
      set(
        prepareCustomConnectorAutomaticOAuthAuthorization$,
        {
          orgId: args.orgId,
          customConnectorId: connector.id,
          storageVersion: connector.storageVersion,
          endpoint: connector.endpoint,
          redirectUri: client.redirectUri,
          state,
          cimdClientId: client.cimdClientId,
          dcrClientMetadata: client.dcrClientMetadata,
          hasOAuthAccount: preflight.hasOAuthAccount,
          definitionUpdatedAt: connector.updatedAt,
          fetchFn: context.network.fetch,
          featureContext,
        },
        signal,
      ),
      signal,
    );
    if (!automatic.ok) {
      return {
        ok: false as const,
        response: automaticOAuthErrorResponse(automatic.error, {
          status: 400,
          message:
            "Automatic MCP OAuth setup failed. Check the server's OAuth configuration or choose another authentication method.",
        }),
      };
    }
    const prepared = automatic.value;
    if (prepared.kind === "none") {
      return { ok: true as const, result: prepared };
    }
    return {
      ok: true as const,
      result: {
        kind: "oauth" as const,
        prepared: {
          authMode: "automatic",
          redirectUri: client.redirectUri,
          state,
          authorizationUrl: prepared.authorizationUrl,
          codeVerifier: prepared.codeVerifier,
          oauthRequestedScopes: prepared.requestedScope,
          context:
            prepared.context satisfies PreparedCustomConnectorAutomaticOAuthStateContext,
        } satisfies PreparedOAuthStart,
      },
    };
  },
);

interface CustomConnectorOAuthStartPersistenceArgs {
  readonly connector: CustomConnectorRow;
  readonly args: StartCustomConnectorOAuth2Args;
  readonly prepared: PreparedOAuthStart;
}

const persistCustomConnectorOAuthStart$ = command(
  async function persistCustomConnectorOAuthStart(
    { set },
    context: CustomConnectorOAuthStartPersistenceArgs,
    signal: AbortSignal,
  ) {
    const db = set(writeDb$);
    const { connector, args, prepared } = context;
    const expiresAt = connectorOAuthStateExpiresAt(args.completionBinding);
    const allowSiblings = !isIntegrationManagedCustomConnector(connector);
    const query = customConnectorOAuthStartSql({
      completionBinding: args.completionBinding,
      orgId: args.orgId,
      userId: args.userId,
      connectorId: connector.id,
      storageVersion: connector.storageVersion,
      definitionUpdatedAt: connector.updatedAt,
      authMode: prepared.authMode,
      allowSiblings,
      account: args.account,
      state: prepared.state,
      redirectUri: prepared.redirectUri,
      authorizationUrl: prepared.authorizationUrl,
      oauthRequestedScopes: prepared.oauthRequestedScopes,
      codeVerifier: prepared.codeVerifier,
      oauthContext: JSON.stringify(prepared.context),
      expiresAt,
    });
    signal.throwIfAborted();
    const [result] = parseRawRows(
      customConnectorOAuthStartResultSchema,
      await db.execute(query),
    );
    signal.throwIfAborted();
    if (!result) {
      throw new Error("Failed to create connector OAuth state");
    }
    if (!result.contractValid) {
      throw new Error(
        "Custom connector credential contract changed during OAuth connection",
      );
    }
    if (args.account.intent === "reconnect" && !result.accountPresent) {
      return { kind: "missing" as const };
    }
    if (
      args.account.intent !== "reconnect" &&
      !allowSiblings &&
      result.accountPresent
    ) {
      return { kind: "sibling-disabled" as const };
    }
    if (result.oauthStateId === null) {
      throw new Error("Failed to create connector OAuth state");
    }
    await set(
      bindConnectionAction$,
      {
        orgId: args.orgId,
        userId: args.userId,
        customConnectorId: connector.id,
        accountMutation: args.account,
      },
      result.oauthStateId,
      signal,
    );
    signal.throwIfAborted();
    return {
      kind: "ready" as const,
      oauthAttemptId: result.oauthStateId,
      expiresAt,
    };
  },
);

type AutomaticNoAuthConnector = CustomConnectorRow & {
  readonly kind: "mcp";
  readonly authMode: "automatic";
  readonly oauthConfig: null;
};

interface AutomaticNoAuthPersistenceContext {
  readonly connector: AutomaticNoAuthConnector;
  readonly args: StartCustomConnectorOAuth2Args;
  readonly preserveOAuth: boolean;
}

const automaticNoAuthPublicationRow = object({
  contract_current: boolean(),
  connection_id: uuid().nullable(),
});

const commitAutomaticNoAuthConnection$ = command(
  async (
    { set },
    context: AutomaticNoAuthPersistenceContext,
    signal: AbortSignal,
  ) => {
    const { connector, args } = context;
    const db = set(writeDb$);
    await set(loadVerifiedCustomConnectorOAuthContract$, {
      userId: args.userId,
      orgId: args.orgId,
      connectorId: connector.id,
      storageVersion: connector.storageVersion,
      authMode: "automatic",
      dbMode: "write",
    });
    signal.throwIfAborted();
    const { resolution } = await set(resolveConnectorConnectionMutation$, {
      orgId: args.orgId,
      userId: args.userId,
      target: { kind: "custom", customConnectorId: connector.id },
      mutation: args.account,
      allowSiblings: true,
    });
    signal.throwIfAborted();
    if (resolution.kind !== "ready") {
      return { resolution, connection: null };
    }
    const statement = automaticNoAuthPublicationSql(
      {
        orgId: args.orgId,
        userId: args.userId,
        authMethod: "none",
        storageVersion: connector.storageVersion,
        tokenExpiresAt: null,
        target: {
          kind: "custom",
          customConnectorId: connector.id,
          oauthScopes: null,
          identity: { kind: "local" },
        },
        resolution: resolution.mutation,
      },
      context.preserveOAuth,
      { definitionUpdatedAt: connector.updatedAt },
    );
    signal.throwIfAborted();
    const [row] = parseRawRows(
      automaticNoAuthPublicationRow,
      await db.execute(statement),
    );
    if (!row) {
      throw new Error("Automatic no-auth publication returned no row");
    }
    if (!row.contract_current) {
      throw new Error(
        "Custom connector credential contract changed during OAuth connection",
      );
    }
    if (row.connection_id === null) {
      return { changed: true as const };
    }
    await Promise.all([
      set(publishCustomConnectorChanged$, args, connector.id),
      set(wakeConnectorRuntimesBestEffort$, {
        scope: { orgId: args.orgId, userId: args.userId },
        targets: [{ kind: "custom", customConnectorId: connector.id }],
      }),
    ]);
    signal.throwIfAborted();
    return { resolution, connection: { id: row.connection_id } };
  },
);

const persistAutomaticNoAuthConnection$ = command(
  async (
    { set },
    context: AutomaticNoAuthPersistenceContext,
    signal: AbortSignal,
  ) => {
    const { connector } = context;
    let postCommitAbort: CapturedConnectorClientInvalidationAbort | undefined;
    const result = await set(commitAutomaticNoAuthConnection$, context, signal);
    if ("changed" in result) {
      signal.throwIfAborted();
      return conflict("Connector changed while connecting; retry the request");
    }
    if (signal.aborted) {
      postCommitAbort = { reason: signal.reason };
    }
    if (result.resolution.kind !== "ready") {
      signal.throwIfAborted();
      return connectorConnectionMutationFailure(result.resolution);
    }
    if (!result.connection) {
      throw new Error("Ready connector mutation did not return a connection");
    }
    if (postCommitAbort) {
      throw postCommitAbort.reason;
    }
    signal.throwIfAborted();
    return {
      result: "connected" as const,
      connector: serialiseCustomConnector({ row: connector }),
      connectionId: result.connection.id,
    };
  },
);

export const loadCustomOAuthStartDefinition$ = command(
  async (
    { set },
    args: Pick<
      StartCustomConnectorOAuth2Args,
      "userId" | "orgId" | "connectorId"
    >,
    signal: AbortSignal,
  ) => {
    const plan = customConnectorRuntimeDefinitionReadPlan({
      orgId: args.orgId,
      userId: args.userId,
      connectorIds: [args.connectorId],
    });
    const [row] = await set(writeDb$)
      .select(plan.columns)
      .from(plan.from)
      .leftJoin(plan.join.table, plan.join.on)
      .where(plan.where)
      .limit(1);
    signal.throwIfAborted();
    return row
      ? normaliseCustomConnectorRow(row.connector, row.oauthConfig)
      : null;
  },
);

export const startCustomConnectorOAuth2$ = command(
  async (
    { get, set },
    args: StartCustomConnectorOAuth2Args & OAuthStartSource,
    signal: AbortSignal,
  ) => {
    // Managed reconciliation can rotate the OAuth configuration before start.
    const connector =
      "connector" in args
        ? args.connector
        : await set(loadCustomOAuthStartDefinition$, args, signal);
    signal.throwIfAborted();
    if (!connector) {
      return notFound("Custom connector not found");
    }
    const customOAuth = isCustomOAuthConnector(connector);
    const automaticOAuth = isAutomaticOAuthConnector(connector);
    if (!customOAuth && !automaticOAuth) {
      return badRequestMessage(
        "Custom connector does not support OAuth 2.0 authentication",
      );
    }
    if (isIntegrationManagedCustomConnector(connector) && !args.feishuContext) {
      return integrationManagedCustomConnectorMutationForbidden();
    }
    if (automaticOAuth && !args.automaticOAuthClient) {
      return badRequestMessage(
        "Automatic OAuth client identity is unavailable",
      );
    }
    const network = set(
      prepareCustomConnectorNetworkFetch$,
      { connector },
      signal,
    );
    let prepared: PreparedOAuthStart;
    if (customOAuth) {
      const config = connector.oauthConfig;
      const additionalScopes =
        args.feishuContext &&
        config.providerAdapter === "feishu" &&
        feishuPlatformFromTokenUrl(config.tokenUrl) === "feishu"
          ? await set(
              loadFeishuMinutesOAuthScopes$,
              {
                installationId: args.feishuContext.installationId,
                appId: config.clientId,
              },
              signal,
            )
          : [];
      if (additionalScopes === null) {
        return badRequestMessage(
          "Unable to verify the Feishu app credentials. Ask a workspace administrator to check the bot configuration.",
        );
      }
      prepared = prepareCustomOAuthStart(connector, args, additionalScopes);
    } else if (automaticOAuth && args.automaticOAuthClient) {
      const featureContext = await get(
        userFeatureSwitchContext(args.orgId, args.userId),
      );
      signal.throwIfAborted();
      const automatic = await set(
        prepareAutomaticOAuthStart$,
        {
          connector,
          args,
          featureContext,
          client: args.automaticOAuthClient,
          network,
        },
        signal,
      );
      if (!automatic.ok) {
        return automatic.response;
      }
      if (automatic.result.kind === "none") {
        return await set(
          persistAutomaticNoAuthConnection$,
          {
            connector,
            args,
            preserveOAuth: automatic.result.discoveryUnavailable,
          },
          signal,
        );
      }
      prepared = automatic.result.prepared;
    } else {
      throw new Error("OAuth connector mode changed during authorization");
    }
    const mutationStart = await set(
      persistCustomConnectorOAuthStart$,
      {
        connector,
        args,
        prepared,
      },
      signal,
    );
    if (mutationStart.kind !== "ready") {
      return connectorConnectionMutationFailure(mutationStart);
    }
    return {
      result: "authorization" as const,
      authorizationUrl: await set(
        connectorStartUrl$,
        mutationStart.oauthAttemptId,
        prepared.authorizationUrl,
        args.completionBinding,
      ),
      connectionId: connectorOAuthAccountIds(
        "custom",
        args.account,
        mutationStart.oauthAttemptId,
      ).reservedId,
      oauthAttemptId: mutationStart.oauthAttemptId,
      nativeCallbackUrl: connectorHttpsCallbackUrl(
        prepared.state,
        mutationStart.oauthAttemptId,
      ),
    };
  },
);

function parsedStoredOAuthScopes(raw: string | null): readonly string[] {
  if (!raw) {
    return [];
  }
  const parsed = array(string().min(1)).safeParse(safeJsonParse(raw));
  return parsed.success ? parsed.data : [];
}

function mcpOAuthReauthorizationScopes(
  baseScopes: readonly string[],
  connection: Pick<StoredConnection, "oauthScopes">,
  challengedScopes: readonly string[],
): readonly string[] | null {
  const storedScopes = parsedStoredOAuthScopes(connection.oauthScopes);
  const parsed = mcpOAuthScopeListSchema.safeParse([
    ...new Set([...baseScopes, ...storedScopes, ...challengedScopes]),
  ]);
  return parsed.success ? parsed.data : null;
}

function automaticOAuthReauthorizationFailure(error: unknown) {
  return automaticOAuthErrorResponse(error, {
    status: 409,
    message:
      "Automatic MCP OAuth authorization changed. Reconnect the account and try again.",
  });
}

function mcpOAuthReauthorizationUnavailable(target: "account" | "connector") {
  return conflict(
    `MCP OAuth reauthorization is unavailable for this ${target}`,
  );
}

interface McpOAuthReauthorizationArgs {
  readonly completionBinding: ConnectorOAuthBinding;
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly connectionId: string;
  readonly scopes: readonly string[];
}

function automaticReauthorizationClient() {
  const clientMetadata = configuredOkouMcpOAuthClientMetadata();
  const [redirectUri] = clientMetadata.redirect_uris;
  if (!redirectUri) {
    throw new Error("Okou MCP OAuth callback is unavailable");
  }
  return { clientMetadata, redirectUri };
}

function oauthConnectionUsableForReauthorization(
  connection: StoredConnection | null,
): connection is StoredConnection {
  return (
    connection !== null &&
    Boolean(connection.encryptedAccessToken) &&
    connectorCredentialStatusForAccess({
      storedNeedsReconnect: connection.needsReconnect,
      tokenExpiresAt: connection.tokenExpiresAt,
      now: nowDate(),
      isRefreshable: Boolean(connection.encryptedRefreshToken),
    }) === "available"
  );
}

function isReauthorizableStaticMcpOAuthConnector(
  connector: CustomConnectorRow,
): connector is CustomConnectorRow & {
  readonly kind: "mcp";
  readonly authMode: "oauth";
  readonly oauthConfig: CustomConnectorOAuthConfigRow;
} {
  return (
    connector.kind === "mcp" &&
    isCustomOAuthConnector(connector) &&
    !isIntegrationManagedCustomConnector(connector) &&
    connector.oauthConfig.providerAdapter === "standard"
  );
}

const startStaticMcpOAuthReauthorization$ = command(
  async (
    { set },
    args: McpOAuthReauthorizationArgs & {
      readonly connector: CustomConnectorRow & {
        readonly kind: "mcp";
        readonly authMode: "oauth";
        readonly oauthConfig: CustomConnectorOAuthConfigRow;
      };
    },
    signal: AbortSignal,
  ) => {
    const { connector } = args;
    const connection = await set(loadCustomOAuthConnection$, {
      dbMode: "write",
      orgId: args.orgId,
      userId: args.userId,
      customConnectorId: connector.id,
      memberConnectorId: args.connectionId,
      storageVersion: connector.storageVersion,
      definitionAuthMode: "oauth",
    });
    signal.throwIfAborted();
    if (!oauthConnectionUsableForReauthorization(connection)) {
      return mcpOAuthReauthorizationUnavailable("account");
    }
    const scopes = mcpOAuthReauthorizationScopes(
      connector.oauthConfig.scopes,
      connection,
      args.scopes,
    );
    if (!scopes) {
      return badRequestMessage("MCP OAuth scope request is too large");
    }
    const { redirectUri } = automaticReauthorizationClient();
    const state = generateConnectorOAuthState();
    const codeVerifier =
      connector.oauthConfig.pkceMethod === "S256" ? createPkceVerifier() : null;
    const authorizationUrl = buildCustomConnectorOAuth2AuthorizationUrl({
      config: connector.oauthConfig,
      redirectUri,
      state,
      codeVerifier,
      scopes,
    });
    const persisted = await set(
      persistCustomConnectorOAuthStart$,
      {
        connector,
        args: {
          completionBinding: args.completionBinding,
          orgId: args.orgId,
          userId: args.userId,
          connectorId: args.connectorId,
          redirectUri,
          account: {
            intent: "reconnect",
            connectionId: args.connectionId,
          },
        },
        prepared: {
          authMode: "oauth",
          redirectUri,
          state,
          authorizationUrl,
          codeVerifier,
          oauthRequestedScopes: scopes.join(" "),
          context: {
            version: 2,
            authMode: "oauth",
            connectorId: connector.id,
            storageVersion: connector.storageVersion,
          },
        },
      },
      signal,
    );
    if (persisted.kind !== "ready") {
      return mcpOAuthReauthorizationUnavailable("account");
    }
    return {
      authorizationUrl: await set(
        connectorStartUrl$,
        persisted.oauthAttemptId,
        authorizationUrl,
        args.completionBinding,
      ),
      expiresAt: persisted.expiresAt.toISOString(),
    };
  },
);

export const startCustomConnectorMcpOAuthReauthorization$ = command(
  async (
    { get, set },
    args: McpOAuthReauthorizationArgs,
    signal: AbortSignal,
  ) => {
    const connector = await get(
      getCustomConnectorById({
        userId: args.userId,
        orgId: args.orgId,
        connectorId: args.connectorId,
      }),
    );
    signal.throwIfAborted();
    if (!connector) {
      return mcpOAuthReauthorizationUnavailable("connector");
    }
    if (isReauthorizableStaticMcpOAuthConnector(connector)) {
      return await set(
        startStaticMcpOAuthReauthorization$,
        { ...args, connector },
        signal,
      );
    }
    if (!isAutomaticOAuthConnector(connector)) {
      return mcpOAuthReauthorizationUnavailable("connector");
    }
    const featureContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();
    const connection = await set(loadCustomOAuthConnection$, {
      dbMode: "write",
      orgId: args.orgId,
      userId: args.userId,
      customConnectorId: connector.id,
      memberConnectorId: args.connectionId,
      storageVersion: connector.storageVersion,
      definitionAuthMode: "automatic",
    });
    signal.throwIfAborted();
    if (!oauthConnectionUsableForReauthorization(connection)) {
      return mcpOAuthReauthorizationUnavailable("account");
    }
    const binding = await set(
      readCustomConnectorAutomaticOAuthBinding$,
      connection.id,
    );
    signal.throwIfAborted();
    if (!binding || binding.customConnectorId !== connector.id) {
      return mcpOAuthReauthorizationUnavailable("account");
    }
    const scopes = mcpOAuthReauthorizationScopes([], connection, args.scopes);
    if (!scopes) {
      return badRequestMessage("MCP OAuth scope request is too large");
    }
    const { clientMetadata, redirectUri } = automaticReauthorizationClient();
    const state = generateConnectorOAuthState();
    const network = set(
      prepareCustomConnectorNetworkFetch$,
      { connector },
      signal,
    );
    const preparedResult = await settle(
      set(
        prepareCustomConnectorAutomaticOAuthReauthorization$,
        {
          binding,
          storageVersion: connector.storageVersion,
          endpoint: connector.endpoint,
          redirectUri,
          cimdClientId: clientMetadata.client_id,
          requestedScope: scopes.join(" "),
          fetchFn: network.fetch,
          state,
          featureContext,
        },
        signal,
      ),
      signal,
    );
    if (!preparedResult.ok) {
      return automaticOAuthReauthorizationFailure(preparedResult.error);
    }
    const prepared = preparedResult.value;
    const persisted = await set(
      persistCustomConnectorOAuthStart$,
      {
        connector,
        args: {
          completionBinding: args.completionBinding,
          orgId: args.orgId,
          userId: args.userId,
          connectorId: args.connectorId,
          redirectUri,
          account: {
            intent: "reconnect",
            connectionId: args.connectionId,
          },
        },
        prepared: {
          authMode: "automatic",
          redirectUri,
          state,
          authorizationUrl: prepared.authorizationUrl,
          codeVerifier: prepared.codeVerifier,
          oauthRequestedScopes: prepared.requestedScope,
          context: prepared.context,
        },
      },
      signal,
    );
    if (persisted.kind !== "ready") {
      return mcpOAuthReauthorizationUnavailable("account");
    }
    return {
      authorizationUrl: await set(
        connectorStartUrl$,
        persisted.oauthAttemptId,
        prepared.authorizationUrl,
        args.completionBinding,
      ),
      expiresAt: persisted.expiresAt.toISOString(),
    };
  },
);

export function parseCustomConnectorOAuthStateContext(
  raw: string | null,
): CustomConnectorOAuthStateContext | null {
  if (!raw) {
    return null;
  }
  const parsed = customConnectorOAuthStateContextSchema.safeParse(
    safeJsonParse(raw),
  );
  return parsed.success ? parsed.data : null;
}

export function parseValidCustomConnectorOAuthState(
  storedState: StoredCustomConnectorOAuthState,
): CustomConnectorOAuthStateContext | null {
  const context = parseCustomConnectorOAuthStateContext(
    storedState.oauthContext,
  );
  if (
    !context ||
    storedState.customConnectorId !== context.connectorId ||
    storedState.storageVersion !== context.storageVersion
  ) {
    return null;
  }
  return context;
}

export function customConnectorOAuthStateMatchesDefinition(
  context: CustomConnectorOAuthStateContext,
  connector: Pick<CustomConnectorRow, "id" | "storageVersion">,
): boolean {
  return (
    connector.id === context.connectorId &&
    connector.storageVersion === context.storageVersion
  );
}

export async function decryptCustomConnectorOAuth2Credentials(
  connector: Pick<CustomConnectorRow, "oauthConfig">,
  featureContext: FeatureSwitchContext,
): Promise<OAuthClientCredentials | null> {
  if (!connector.oauthConfig) {
    return null;
  }
  if (connector.oauthConfig.providerAdapter === "teams") {
    const { clientId, tokenUrl } = connector.oauthConfig;
    const clientSecret = env("MICROSOFT_OAUTH_CLIENT_SECRET");
    return tokenUrl === TEAMS_TOKEN_URL &&
      clientId === env("MICROSOFT_OAUTH_CLIENT_ID") &&
      clientSecret
      ? { clientId, clientSecret }
      : null;
  }
  if (connector.oauthConfig.tokenEndpointAuthMethod === "none") {
    if (connector.oauthConfig.encryptedClientSecret !== null) {
      return null;
    }
    return {
      clientId: connector.oauthConfig.clientId,
      clientSecret: null,
    };
  }
  if (connector.oauthConfig.encryptedClientSecret === null) {
    return null;
  }
  return {
    clientId: connector.oauthConfig.clientId,
    clientSecret: await decryptStoredSecretValue(
      connector.oauthConfig.encryptedClientSecret,
      featureContext,
    ),
  };
}

export async function encryptTokenValues(args: {
  readonly token: CustomConnectorOAuthTokenResult;
  readonly fallbackRefreshToken?: string;
  readonly fallbackEncryptedIdToken?: string;
  readonly featureContext: FeatureSwitchContext;
}): Promise<{
  readonly accessToken: string;
  readonly refreshToken: string | null;
  readonly idToken: string | null;
}> {
  const refreshToken = args.token.refreshToken ?? args.fallbackRefreshToken;
  const [accessToken, encryptedRefreshToken, encryptedIdToken] =
    await Promise.all([
      encryptStoredSecretValue(args.token.accessToken, args.featureContext),
      refreshToken
        ? encryptStoredSecretValue(refreshToken, args.featureContext)
        : Promise.resolve(null),
      args.token.idToken
        ? encryptStoredSecretValue(args.token.idToken, args.featureContext)
        : Promise.resolve(args.fallbackEncryptedIdToken ?? null),
    ]);
  return {
    accessToken,
    refreshToken: encryptedRefreshToken,
    idToken: encryptedIdToken,
  };
}

export function connectionTokenRows(args: {
  readonly connectionId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly encrypted: Awaited<ReturnType<typeof encryptTokenValues>>;
}): (typeof secrets.$inferInsert)[] {
  const entries = [
    [
      CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_SECRET_NAME,
      args.encrypted.accessToken,
    ],
    [
      CUSTOM_CONNECTOR_OAUTH_REFRESH_TOKEN_SECRET_NAME,
      args.encrypted.refreshToken,
    ],
    [CUSTOM_CONNECTOR_OAUTH_ID_TOKEN_SECRET_NAME, args.encrypted.idToken],
  ] as const;
  return entries.flatMap(([name, encryptedValue]) => {
    return encryptedValue
      ? [
          {
            name,
            encryptedValue,
            type: "connector" as const,
            connectorId: args.connectionId,
            userId: args.userId,
            orgId: args.orgId,
          },
        ]
      : [];
  });
}

const replaceConnectionTokens$ = command(
  async (
    { set },
    args: {
      readonly connectionId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly storedIdentity: StoredConnection;
      readonly definitionUpdatedAt: Date;
      readonly token: CustomConnectorOAuthTokenResult;
      readonly fallbackRefreshToken?: string;
      readonly fallbackEncryptedIdToken?: string;
      readonly featureContext: FeatureSwitchContext;
    },
  ): Promise<
    | { readonly kind: "replaced"; readonly encryptedAccessToken: string }
    | { readonly kind: "publication-lost" }
  > => {
    const identity = resolveRefreshedOAuthIdentity(
      args.storedIdentity,
      args.token.userInfo,
    );
    const encrypted = await encryptTokenValues(args);
    const db = set(writeDb$);
    const claimed = db.$with("claimed_custom_oauth_refresh").as(
      db
        .update(connectors)
        .set({
          tokenExpiresAt: args.token.expiresAt,
          needsReconnect: false,
          reconnectReason: null,
          ...(args.token.scopes === null
            ? {}
            : { oauthScopes: JSON.stringify(args.token.scopes) }),
          ...(identity.kind === "update"
            ? {
                externalId: identity.externalId,
                externalUsername: identity.externalUsername,
                externalEmail: identity.externalEmail,
              }
            : {}),
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(connectors.id, args.connectionId),
            eq(connectors.orgId, args.orgId),
            eq(connectors.userId, args.userId),
            exists(
              new QueryBuilder()
                .select({ id: orgCustomConnectors.id })
                .from(orgCustomConnectors)
                .where(
                  and(
                    eq(orgCustomConnectors.id, connectors.customConnectorId),
                    eq(orgCustomConnectors.orgId, args.orgId),
                    customConnectorVisibleTo(args.userId),
                    customConnectorNetworkPublicationCondition(args),
                  ),
                ),
            ),
            storedRefreshTokenCondition(
              args.connectionId,
              args.storedIdentity.encryptedRefreshToken,
              CUSTOM_CONNECTOR_OAUTH_REFRESH_TOKEN_SECRET_NAME,
            ),
          ),
        )
        .returning({
          id: connectors.id,
          auditEventId: connectorAccountAuditSql(
            "account.credentials_refreshed",
          ).as("audit_event_id"),
        }),
    );
    const removed = db.$with("removed_custom_oauth_secrets").as(
      db
        .delete(secrets)
        .where(
          inArray(
            secrets.connectorId,
            db.select({ id: claimed.id }).from(claimed),
          ),
        )
        .returning({ id: secrets.id }),
    );
    const tokenRows = connectionTokenRows({ ...args, encrypted });
    const values = sql.join(
      tokenRows.map((row) => {
        return sql`(${row.name}, ${row.encryptedValue})`;
      }),
      sql`, `,
    );
    // Keep database defaults for secret IDs/timestamps. Exhaust deletion before
    // inserting the replacement names, and gate every credential on the CAS winner.
    const inserted = db.$with("inserted_custom_oauth_secrets", {
      id: secrets.id,
    }).as(sql`INSERT INTO ${secrets}
      (name, encrypted_value, type, connector_id, user_id, org_id)
    SELECT token.name, token.encrypted_value, 'connector', ${claimed.id},
      ${args.userId}, ${args.orgId}
    FROM ${claimed}
    CROSS JOIN (VALUES ${values}) AS token(name, encrypted_value)
    WHERE ${gte(db.select({ count: count() }).from(removed), 0)}
    RETURNING id`);
    const [published] = await db
      .with(claimed, removed, inserted)
      .select({ id: claimed.id })
      .from(claimed)
      .where(gte(db.select({ count: count() }).from(inserted), 0));
    return published
      ? { kind: "replaced", encryptedAccessToken: encrypted.accessToken }
      : { kind: "publication-lost" };
  },
);

const readCustomConnectorAutomaticOAuthBinding$ = command(
  async ({ set }, connectionId: string) => {
    const db = set(writeDb$);
    const plan = customConnectorAutomaticOAuthBindingReadPlan(connectionId);
    const [row] = await db
      .select(plan.columns)
      .from(customConnectorAccountOauthBindings)
      .innerJoin(connectors, plan.accountJoin)
      .innerJoin(orgCustomConnectors, plan.connectorJoin)
      .leftJoin(orgCustomConnectorDcrRegistrations, plan.registrationJoin)
      .where(plan.condition)
      .limit(1);
    return customConnectorAutomaticOAuthBindingFromRow(row);
  },
);

function customOAuthConnectionTarget(
  connectorId: string,
  token: CustomConnectorOAuthTokenResult,
  issuer?: string,
) {
  return {
    kind: "custom" as const,
    customConnectorId: connectorId,
    oauthScopes: token.scopes,
    identity: token.userInfo
      ? {
          kind: "external" as const,
          issuer,
          externalId: token.userInfo.id,
          externalUsername: token.userInfo.username,
          externalEmail: token.userInfo.email,
        }
      : { kind: "local" as const, issuer },
  };
}

interface StoreCustomConnectorOAuth2ConnectionArgs {
  readonly teamsLink?: SQL;
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly storageVersion: number;
  readonly definitionUpdatedAt: Date;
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

type StoreCustomConnectorOAuth2ConnectionResult =
  | {
      readonly kind: "stored";
      readonly connectionId: string;
      readonly getStartedTaskEventId: string;
    }
  | { readonly kind: "missing" | "ambiguous" | "sibling-disabled" };

const customOAuthPublicationRow = object({
  connection_id: uuid().nullable(),
  complete: literal(1),
}).strict();

export const storeCustomConnectorOAuth2Connection$ = command(
  async function storeCustomConnectorOAuth2Connection(
    { set },
    args: StoreCustomConnectorOAuth2ConnectionArgs,
    signal: AbortSignal,
  ): Promise<StoreCustomConnectorOAuth2ConnectionResult> {
    const encrypted = await encryptTokenValues(args);
    signal.throwIfAborted();
    const contractRef = {
      orgId: args.orgId,
      connectorId: args.connectorId,
      storageVersion: args.storageVersion,
      authMode: args.automaticOAuthBinding
        ? ("automatic" as const)
        : ("oauth" as const),
    };
    const contract = await set(loadVerifiedCustomConnectorOAuthContract$, {
      ...contractRef,
      userId: args.userId,
      dbMode: "write",
    });
    signal.throwIfAborted();
    if ((contract.providerAdapter === "teams") !== Boolean(args.teamsLink)) {
      throw new Error("Teams credentials require a verified Teams account");
    }
    const { resolution, accountRevision } = await set(
      resolveConnectorConnectionMutation$,
      {
        orgId: args.orgId,
        userId: args.userId,
        target: { kind: "custom", customConnectorId: args.connectorId },
        mutation: args.account,
        matchExternalIssuer: args.automaticOAuthBinding?.issuer,
        matchExternalId:
          args.account.intent === "add" ? args.token.userInfo?.id : undefined,
        allowSiblings: !isIntegrationManagedCustomConnectorProviderAdapter(
          contract.providerAdapter,
        ),
      },
      signal,
    );
    signal.throwIfAborted();
    const metadata =
      resolution.kind === "ready"
        ? customOAuthWriteArgs(args, resolution)
        : null;
    const getStartedTaskEventId = randomUUID();
    const query = customOAuthConnectionPublicationSql({
      getStartedTaskEventId,
      ...contractRef,
      integrationLink: args.teamsLink,
      userId: args.userId,
      definitionUpdatedAt: args.definitionUpdatedAt,
      providerAdapter: contract.providerAdapter,
      account: metadata === null ? null : { metadata, accountRevision },
      // The statement replaces this descriptor's ID with its actual winning account.
      tokens: connectionTokenRows({
        ...args,
        connectionId: "00000000-0000-4000-8000-000000000000",
        encrypted,
      }),
      binding: args.automaticOAuthBinding
        ? { customConnectorId: args.connectorId, ...args.automaticOAuthBinding }
        : null,
    });
    signal.throwIfAborted();
    // Finish the admitted publication before the caller observes post-commit abort.
    return await set(executeCustomOAuthPublication$, {
      query,
      resolution,
      getStartedTaskEventId,
    });
  },
);

const executeCustomOAuthPublication$ = command(
  async (
    { set },
    args: {
      readonly query: SQL;
      readonly resolution:
        | { readonly kind: "ready" }
        | { readonly kind: "missing" | "ambiguous" | "sibling-disabled" };
      readonly getStartedTaskEventId: string;
    },
  ): Promise<StoreCustomConnectorOAuth2ConnectionResult> => {
    const db = set(writeDb$);
    const result = await settle(
      (async () => {
        return parseRawRows(
          customOAuthPublicationRow,
          await db.execute(args.query),
        );
      })(),
    );
    if (!result.ok) {
      if (safeSqlStateCode(result.error) === "22012") {
        throw new Error(
          "Custom connector account or credential contract changed while connecting; submit the connection again",
          { cause: result.error },
        );
      }
      throw result.error;
    }
    const rows = result.value;
    const [published] = rows;
    if (rows.length !== 1 || !published) {
      throw new Error("Custom OAuth publication returned an invalid result");
    }
    if (args.resolution.kind !== "ready") {
      return args.resolution;
    }
    if (published.connection_id === null) {
      throw new Error("Custom OAuth publication did not return its account");
    }
    return {
      kind: "stored",
      connectionId: published.connection_id,
      getStartedTaskEventId: args.getStartedTaskEventId,
    };
  },
);

interface StoredConnection {
  readonly id: string;
  readonly tokenExpiresAt: Date | null;
  readonly needsReconnect: boolean;
  readonly oauthScopes: string | null;
  readonly externalId: string | null;
  readonly externalUsername: string | null;
  readonly externalEmail: string | null;
  readonly encryptedAccessToken: string | null;
  readonly encryptedRefreshToken: string | null;
  readonly encryptedIdToken: string | null;
}

function storedConnectionFromRows(
  connection: Omit<
    StoredConnection,
    "encryptedAccessToken" | "encryptedRefreshToken" | "encryptedIdToken"
  >,
  tokenRows: readonly {
    readonly secretName: string;
    readonly encryptedValue: (typeof secrets.$inferSelect)["encryptedValue"];
  }[],
): StoredConnection {
  const tokensByName = new Map(
    tokenRows.map((row) => {
      return [row.secretName, row.encryptedValue] as const;
    }),
  );
  return {
    ...connection,
    encryptedAccessToken:
      tokensByName.get(CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_SECRET_NAME) ?? null,
    encryptedRefreshToken:
      tokensByName.get(CUSTOM_CONNECTOR_OAUTH_REFRESH_TOKEN_SECRET_NAME) ??
      null,
    encryptedIdToken:
      tokensByName.get(CUSTOM_CONNECTOR_OAUTH_ID_TOKEN_SECRET_NAME) ?? null,
  };
}

function connectionAccessTokenIsCurrent(connection: StoredConnection): boolean {
  const refreshLeewayMs = connection.encryptedRefreshToken
    ? TOKEN_REFRESH_LEEWAY_MS
    : 0;
  return (
    !connection.tokenExpiresAt ||
    connection.tokenExpiresAt.getTime() > nowDate().getTime() + refreshLeewayMs
  );
}

interface AvailableCustomConnectorOAuth2AccessToken {
  readonly kind: "available";
  readonly encryptedAccessToken: string;
  readonly tokenExpiresAt: Date | null;
  readonly status: "current" | "refreshed";
}

type CustomConnectorOAuth2AccessTokenResolution =
  | AvailableCustomConnectorOAuth2AccessToken
  | { readonly kind: "unavailable" }
  | { readonly kind: "reconnect-required" };

function storedConnectionAccessToken(
  connection: StoredConnection,
):
  AvailableCustomConnectorOAuth2AccessToken | { readonly kind: "unavailable" } {
  if (!connection.encryptedAccessToken) {
    return { kind: "unavailable" };
  }
  return {
    kind: "available",
    encryptedAccessToken: connection.encryptedAccessToken,
    tokenExpiresAt: connection.tokenExpiresAt,
    status: "current",
  };
}

export class CustomConnectorOAuthTokenTransportError extends Error {
  constructor(cause: unknown) {
    super("Custom connector OAuth 2.0 token request failed", { cause });
    this.name = "CustomConnectorOAuthTokenTransportError";
  }
}

export class CustomConnectorOAuth2TokenRefreshError extends Error {
  constructor(cause: unknown) {
    super("Custom connector OAuth 2.0 token refresh failed", { cause });
    this.name = "CustomConnectorOAuth2TokenRefreshError";
  }
}

interface ResolveCustomConnectorOAuth2AccessTokenArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly connector: CustomConnectorRow;
  readonly memberConnectorId: string;
  readonly featureContext: FeatureSwitchContext;
  readonly forceRefresh?: boolean;
}

/**
 * A concurrent refresh or reconnect won publication. Serve its credential when
 * usable; otherwise report the credential unavailable for this request.
 */
function currentAfterLostPublication(
  current: StoredConnection | null,
): CustomConnectorOAuth2AccessTokenResolution {
  if (!current) {
    return { kind: "unavailable" };
  }
  if (current.needsReconnect) {
    return { kind: "reconnect-required" };
  }
  const accessToken = storedConnectionAccessToken(current);
  return accessToken.kind === "available" &&
    connectionAccessTokenIsCurrent(current)
    ? accessToken
    : { kind: "unavailable" };
}

const loadCustomOAuthConnection$ = command(
  async (
    { get, set },
    args: CustomConnectorOAuthConnectionReadIdentity & {
      readonly dbMode: "read" | "write";
    },
  ): Promise<StoredConnection | null> => {
    const db = args.dbMode === "write" ? set(writeDb$) : get(db$);
    const plan = customConnectorOAuthConnectionReadPlan(args);
    const [row] = await db
      .select(plan.columns)
      .from(connectors)
      .innerJoin(orgCustomConnectors, plan.definitionJoin)
      .where(plan.condition)
      .limit(1);
    return row ? storedConnectionFromRows(row, row.tokens) : null;
  },
);

const markCustomOAuthRefreshReconnect$ = command(
  async (
    { set },
    args: {
      readonly connectionId: string;
      readonly observedEncryptedRefreshToken: string | null;
      readonly reason:
        "missing_refresh_token" | "authorization_expired_or_revoked";
    },
  ): Promise<{ readonly kind: "reconnect-required" | "publication-lost" }> => {
    const [updated] = await set(writeDb$)
      .update(connectors)
      .set({
        needsReconnect: true,
        reconnectReason: args.reason,
        updatedAt: nowDate(),
      })
      .where(
        customConnectorRefreshReconnectCondition(
          args.connectionId,
          args.observedEncryptedRefreshToken,
          CUSTOM_CONNECTOR_OAUTH_REFRESH_TOKEN_SECRET_NAME,
        ),
      )
      .returning({
        id: connectors.id,
        auditEventId: connectorAccountAuditSql("account.reconnect_required").as(
          "audit_event_id",
        ),
      });
    return updated
      ? { kind: "reconnect-required" }
      : { kind: "publication-lost" };
  },
);
const retireAutomaticOAuthRefreshRegistration$ = command(
  async (
    { set },
    registrationId: string,
  ): Promise<{ readonly kind: "reconnect-required" }> => {
    await set(writeDb$).execute(
      retireCustomConnectorDcrRegistrationSql(registrationId, nowDate()),
    );
    return { kind: "reconnect-required" };
  },
);

const handleAutomaticOAuthRefreshFailure$ = command(
  async (
    { set },
    args: {
      readonly connectionId: string;
      readonly observedEncryptedRefreshToken: string;
      readonly binding: CustomConnectorAutomaticOAuthBinding;
      readonly error: unknown;
    },
  ): Promise<{ readonly kind: "reconnect-required" | "publication-lost" }> => {
    if (
      isAutomaticOAuthInvalidClient(args.error) &&
      args.binding.registrationMethod === "dcr"
    ) {
      return await set(
        retireAutomaticOAuthRefreshRegistration$,
        args.binding.dcrRegistration.id,
      );
    }
    if (
      isAutomaticOAuthInvalidGrant(args.error) ||
      isAutomaticOAuthInvalidClient(args.error) ||
      (args.error instanceof McpAutomaticOAuthError &&
        args.error.kind === "binding-drift")
    ) {
      return await set(markCustomOAuthRefreshReconnect$, {
        connectionId: args.connectionId,
        observedEncryptedRefreshToken: args.observedEncryptedRefreshToken,
        reason: "authorization_expired_or_revoked",
      });
    }
    if (args.error instanceof McpAutomaticOAuthError) {
      throw new CustomConnectorOAuth2TokenRefreshError(args.error);
    }
    throw args.error;
  },
);

type RefreshedProviderTokenOutcome =
  | {
      readonly kind: "refreshed";
      readonly refreshToken: string;
      readonly token: CustomConnectorOAuthTokenResult;
    }
  | {
      readonly kind: "unavailable" | "reconnect-required" | "publication-lost";
    };

/**
 * Settle an irreversible provider refresh without discarding an issued rotated
 * token if the caller aborts during optional post-refresh identity discovery;
 * failures (including aborts before token issuance) still propagate abort.
 */
async function settleProviderRefresh<T>(
  task: Promise<T>,
  signal: AbortSignal,
): Promise<
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly error: unknown }
> {
  const result = await settleIncludingAbort(task);
  if (!result.ok) {
    throwIfAbort(result.error);
    signal.throwIfAborted();
  }
  return result;
}

const requestProviderRefreshToken$ = command(
  async (
    { set },
    args: ResolveCustomConnectorOAuth2AccessTokenArgs & {
      readonly connection: StoredConnection;
      readonly encryptedRefreshToken: string;
    },
    signal: AbortSignal,
  ): Promise<RefreshedProviderTokenOutcome> => {
    const { connection, connector, encryptedRefreshToken } = args;
    if (isAutomaticOAuthConnector(connector)) {
      const binding = await set(
        readCustomConnectorAutomaticOAuthBinding$,
        connection.id,
      );
      signal.throwIfAborted();
      if (!binding) {
        return await set(markCustomOAuthRefreshReconnect$, {
          connectionId: connection.id,
          observedEncryptedRefreshToken: encryptedRefreshToken,
          reason: "authorization_expired_or_revoked",
        });
      }
      if (
        binding.registrationMethod === "dcr" &&
        binding.dcrRegistration.expiresAt !== null &&
        binding.dcrRegistration.expiresAt <= nowDate()
      ) {
        return await set(
          retireAutomaticOAuthRefreshRegistration$,
          binding.dcrRegistration.id,
        );
      }
      const refreshToken = await decryptStoredSecretValue(
        encryptedRefreshToken,
        args.featureContext,
      );
      signal.throwIfAborted();
      const { clientMetadata, redirectUri } = automaticReauthorizationClient();
      const network = set(
        prepareCustomConnectorNetworkFetch$,
        { connector },
        signal,
      );
      const refreshResult = await settleProviderRefresh(
        set(
          refreshCustomConnectorAutomaticOAuthToken$,
          {
            binding,
            endpoint: connector.endpoint,
            redirectUri,
            cimdClientId: clientMetadata.client_id,
            fetchFn: network.fetch,
            refreshToken,
            featureContext: args.featureContext,
          },
          signal,
        ),
        signal,
      );
      if (!refreshResult.ok) {
        return await set(handleAutomaticOAuthRefreshFailure$, {
          connectionId: connection.id,
          observedEncryptedRefreshToken: encryptedRefreshToken,
          binding,
          error: refreshResult.error,
        });
      }
      return { kind: "refreshed", refreshToken, token: refreshResult.value };
    }
    if (!isCustomOAuthConnector(connector)) {
      return { kind: "unavailable" };
    }
    const [credentials, refreshToken] = await Promise.all([
      decryptCustomConnectorOAuth2Credentials(connector, args.featureContext),
      decryptStoredSecretValue(encryptedRefreshToken, args.featureContext),
    ]);
    signal.throwIfAborted();
    if (!credentials) {
      return { kind: "unavailable" };
    }
    const network = set(
      prepareCustomConnectorNetworkFetch$,
      { connector },
      signal,
    );
    const refreshResult = await settleProviderRefresh(
      refreshCustomConnectorOAuth2Token(
        {
          config: connector.oauthConfig,
          clientSecret: credentials.clientSecret,
          refreshToken,
          fetchFn: network.fetch,
        },
        signal,
      ),
      signal,
    );
    if (!refreshResult.ok) {
      if (
        !isOAuthProviderHttpError(refreshResult.error) ||
        refreshResult.error.oauthError !== "invalid_grant"
      ) {
        throw new CustomConnectorOAuth2TokenRefreshError(refreshResult.error);
      }
      return await set(markCustomOAuthRefreshReconnect$, {
        connectionId: connection.id,
        observedEncryptedRefreshToken: encryptedRefreshToken,
        reason: "authorization_expired_or_revoked",
      });
    }
    if (connector.oauthConfig.providerAdapter === "teams") {
      const token = refreshResult.value;
      const scopes = teamsFileGrantedScopes(token.scopes);
      if (!scopes || !token.expiresAt || token.expiresAt <= nowDate()) {
        return await set(markCustomOAuthRefreshReconnect$, {
          connectionId: connection.id,
          observedEncryptedRefreshToken: encryptedRefreshToken,
          reason: "authorization_expired_or_revoked",
        });
      }
      return {
        kind: "refreshed",
        refreshToken,
        token: { ...token, idToken: null, scopes },
      };
    }
    return { kind: "refreshed", refreshToken, token: refreshResult.value };
  },
);

/**
 * Ordinary refresh: KMS, binding/registration reads and provider HTTP run
 * outside any transaction; publication compares the consumed refresh token.
 */
const refreshStoredOAuthConnection$ = command(
  async (
    { set },
    args: ResolveCustomConnectorOAuth2AccessTokenArgs & {
      readonly connection: StoredConnection;
    },
    signal: AbortSignal,
  ): Promise<
    | CustomConnectorOAuth2AccessTokenResolution
    | { readonly kind: "publication-lost" }
  > => {
    const { connection, connector } = args;
    if (!connection.encryptedRefreshToken) {
      return await set(markCustomOAuthRefreshReconnect$, {
        connectionId: connection.id,
        observedEncryptedRefreshToken: null,
        reason: "missing_refresh_token",
      });
    }
    const outcome = await set(
      requestProviderRefreshToken$,
      { ...args, encryptedRefreshToken: connection.encryptedRefreshToken },
      signal,
    );
    if (outcome.kind !== "refreshed") {
      return outcome;
    }
    const replacement = await set(replaceConnectionTokens$, {
      connectionId: connection.id,
      orgId: args.orgId,
      userId: args.userId,
      storedIdentity: connection,
      definitionUpdatedAt: connector.updatedAt,
      token: outcome.token,
      fallbackRefreshToken: outcome.refreshToken,
      fallbackEncryptedIdToken: connection.encryptedIdToken ?? undefined,
      featureContext: args.featureContext,
    });
    signal.throwIfAborted();
    if (replacement.kind === "publication-lost") {
      return replacement;
    }
    return {
      kind: "available",
      encryptedAccessToken: replacement.encryptedAccessToken,
      tokenExpiresAt: outcome.token.expiresAt,
      status: "refreshed",
    };
  },
);

const resolveCustomConnectorOAuth2AccessToken$ = command(
  async (
    { set },
    args: ResolveCustomConnectorOAuth2AccessTokenArgs,
    signal: AbortSignal,
  ): Promise<CustomConnectorOAuth2AccessTokenResolution> => {
    const definitionAuthMode = isAutomaticOAuthConnector(args.connector)
      ? ("automatic" as const)
      : isCustomOAuthConnector(args.connector)
        ? ("oauth" as const)
        : null;
    if (!definitionAuthMode) {
      return { kind: "unavailable" };
    }
    const readArgs = {
      dbMode: "read" as const,
      orgId: args.orgId,
      userId: args.userId,
      customConnectorId: args.connector.id,
      memberConnectorId: args.memberConnectorId,
      storageVersion: args.connector.storageVersion,
      definitionAuthMode,
    };
    const connection = await set(loadCustomOAuthConnection$, readArgs);
    signal.throwIfAborted();
    if (!connection) {
      return { kind: "unavailable" };
    }
    const accessToken = storedConnectionAccessToken(connection);
    if (
      !connection.needsReconnect &&
      accessToken.kind === "available" &&
      connectionAccessTokenIsCurrent(connection) &&
      (!args.forceRefresh || !connection.encryptedRefreshToken)
    ) {
      return accessToken;
    }
    const refreshed = await set(
      refreshStoredOAuthConnection$,
      { ...args, connection },
      signal,
    );
    if (refreshed.kind !== "publication-lost") {
      return refreshed;
    }
    const current = await set(loadCustomOAuthConnection$, {
      ...readArgs,
      dbMode: "write",
    });
    signal.throwIfAborted();
    return currentAfterLostPublication(current);
  },
);

export const resolveCurrentCustomConnectorOAuth2AccessToken$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly customConnectorId: string;
      readonly memberConnectorId: string;
      readonly featureContext: FeatureSwitchContext;
      readonly forceRefresh?: boolean;
    },
    signal: AbortSignal,
  ): Promise<CustomConnectorOAuth2AccessTokenResolution> => {
    const connector = await get(
      getCustomConnectorById({
        userId: args.userId,
        orgId: args.orgId,
        connectorId: args.customConnectorId,
      }),
    );
    signal.throwIfAborted();
    if (
      !connector?.enabled ||
      (connector.oauthConfig?.providerAdapter === "teams" &&
        !isFeatureEnabled(
          FeatureSwitchKey.TeamsFileConnector,
          args.featureContext,
        ))
    ) {
      return { kind: "unavailable" };
    }
    return await set(
      resolveCustomConnectorOAuth2AccessToken$,
      { ...args, connector },
      signal,
    );
  },
);

function customOAuthWriteArgs(
  args: StoreCustomConnectorOAuth2ConnectionArgs,
  resolution: Extract<ConnectorConnectionMutationResolution, { kind: "ready" }>,
): ConnectorConnectionWriteArgs {
  return {
    orgId: args.orgId,
    userId: args.userId,
    authMethod: "oauth",
    storageVersion: args.storageVersion,
    tokenExpiresAt: args.token.expiresAt,
    target: customOAuthConnectionTarget(
      args.connectorId,
      args.token,
      args.automaticOAuthBinding?.issuer,
    ),
    resolution: resolution.mutation,
    insertConnectionId: args.insertConnectionId,
  };
}
