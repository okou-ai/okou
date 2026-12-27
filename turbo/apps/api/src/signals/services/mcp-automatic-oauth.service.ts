import {
  Client,
  IssuerMismatchError,
  OAuthError,
  RegistrationRejectedError,
  StreamableHTTPClientTransport,
  checkResourceAllowed,
  discoverAuthorizationServerMetadata,
  discoverOAuthProtectedResourceMetadata,
  exchangeAuthorization,
  extractWWWAuthenticateParams,
  refreshAuthorization,
  resourceUrlFromServerUrl,
  selectClientAuthMethod,
  startAuthorization,
  validateAuthorizationResponseIssuer,
  type AuthProvider,
  type AuthorizationServerMetadata,
  type OAuthClientInformationMixed,
  type OAuthClientMetadata,
  type OAuthProtectedResourceMetadata,
  type OAuthTokens,
  type FetchLike,
} from "@modelcontextprotocol/client";
import {
  number,
  object,
  string,
  url,
  enum as zEnum,
  ZodError,
  type infer as zInfer,
} from "zod";

import { nowDate } from "../../lib/time";
import { safeSync, settle } from "../utils";
import {
  McpOAuthUnsafeUrlError,
  McpOAuthUnattributedResponseError,
  mcpOAuthSafeFetch,
  validateMcpOAuthUrl,
} from "./mcp-oauth-safe-fetch.service";
import { CustomConnectorNetworkError } from "./custom-connector-network-error";
import {
  discoverMcpAutomaticOAuthUserInfo,
  type McpAutomaticOAuthUserInfo,
} from "./mcp-oauth-identity.service";

const MCP_OPTIONAL_RESOURCE_DISCOVERY_TIMEOUT_MS = 5000;

export interface McpAutomaticOAuthDcrRegistration {
  readonly id: string;
  readonly issuer: string;
  readonly clientId: string;
  readonly tokenEndpointAuthMethod:
    "none" | "client_secret_basic" | "client_secret_post";
  readonly hasClientSecret: boolean;
  readonly registeredScopes: readonly string[];
  readonly redirectUri: string;
  readonly issuedAt: Date;
  readonly expiresAt: Date | null;
}

const tokenEndpointAuthMethodSchema = zEnum([
  "none",
  "client_secret_basic",
  "client_secret_post",
]);

export interface McpAutomaticOAuthDcrClientStore {
  readBoundClient(registrationId: string): Promise<
    | (McpAutomaticOAuthDcrRegistration & {
        readonly clientSecret: string | undefined;
      })
    | null
  >;
}

export type McpAutomaticOAuthDcrRegistrationInput = Omit<
  McpAutomaticOAuthDcrRegistration,
  "id" | "hasClientSecret"
> & {
  readonly clientSecret: string | undefined;
};

/** Owner adapters enforce registration identity and encryption. */
export interface McpAutomaticOAuthDcrStore extends McpAutomaticOAuthDcrClientStore {
  readByIssuer(
    issuer: string,
  ): Promise<McpAutomaticOAuthDcrRegistration | null>;
  hasLinkedAccounts(registrationId: string): Promise<boolean>;
  retire(registrationId: string): Promise<void>;
  create(
    registration: McpAutomaticOAuthDcrRegistrationInput,
    signal: AbortSignal,
  ): Promise<McpAutomaticOAuthDcrRegistration>;
}

type McpAutomaticOAuthDcrPreparationStore = Omit<
  McpAutomaticOAuthDcrStore,
  "readBoundClient"
>;

export type McpAutomaticOAuthBinding = {
  readonly issuer: string;
  readonly resource: string;
  readonly resourceMetadataUrl: string | null;
  readonly tokenEndpoint: string;
  readonly clientId: string;
  readonly tokenEndpointAuthMethod:
    "none" | "client_secret_basic" | "client_secret_post";
} & (
  | { readonly registrationMethod: "cimd"; readonly dcrRegistration: null }
  | {
      readonly registrationMethod: "dcr";
      readonly dcrRegistration: McpAutomaticOAuthDcrRegistration;
    }
);

type AutomaticOAuthIncompatibleReason =
  | "invalid-authentication-response"
  | "invalid-discovery-metadata"
  | "unsupported-authorization"
  | "registration-unavailable"
  | "registration-rejected"
  | "invalid-registration"
  | "registration-conflict";

type AutomaticOAuthFailure =
  | { readonly kind: "network"; readonly reason: "network-unavailable" }
  | { readonly kind: "unknown"; readonly reason: "response-unattributed" }
  | {
      readonly kind: "unsafe";
      readonly reason: "unsafe-url";
    }
  | {
      readonly kind: "temporary";
      readonly reason: "temporary-upstream";
    }
  | {
      readonly kind: "binding-drift";
      readonly reason: "binding-drift";
    }
  | {
      readonly kind: "incompatible";
      readonly reason: AutomaticOAuthIncompatibleReason;
    };

type AutomaticOAuthFailureKind = AutomaticOAuthFailure["kind"];

type AutomaticOAuthRemoteOperation =
  | "MCP authorization challenge"
  | "protected resource discovery"
  | "authorization server discovery"
  | "authorization endpoint validation"
  | "dynamic client registration"
  | "authorization request"
  | "authorization-code exchange"
  | "token refresh";

export class McpAutomaticOAuthError extends Error {
  readonly kind: AutomaticOAuthFailureKind;
  readonly reason: AutomaticOAuthFailure["reason"];

  constructor(
    failure: AutomaticOAuthFailure,
    message: string,
    cause?: unknown,
  ) {
    super(message, cause === undefined ? undefined : { cause });
    this.name = "McpAutomaticOAuthError";
    this.kind = failure.kind;
    this.reason = failure.reason;
  }
}

function externalErrorCode(error: unknown): string | null {
  if (
    typeof error !== "object" ||
    error === null ||
    !("code" in error) ||
    typeof error.code !== "string"
  ) {
    return null;
  }
  return error.code;
}

function externalErrorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

const TEMPORARY_UPSTREAM_ERROR_CODES: readonly string[] = Object.freeze([
  "server_error",
  "temporarily_unavailable",
  "EAI_AGAIN",
  "ECONNREFUSED",
  "ECONNRESET",
  "EFORMERR",
  "EHOSTUNREACH",
  "ENETUNREACH",
  "ENOTFOUND",
  "ENOTIMP",
  "EREFUSED",
  "ESERVFAIL",
  "ETIMEDOUT",
  "ETIMEOUT",
]);

function isTemporaryUpstreamError(error: unknown): boolean {
  const code = externalErrorCode(error);
  if (code !== null && TEMPORARY_UPSTREAM_ERROR_CODES.includes(code)) {
    return true;
  }
  const message = externalErrorMessage(error);
  return (
    /HTTP (?:408|429|5\d\d)/u.test(message) ||
    /timed? ?out|aborted|socket|network/iu.test(message)
  );
}

function temporaryUpstreamStatus(status: number): boolean {
  return status === 408 || status === 429 || status >= 500;
}

function incompatibleRemoteFailureReason(
  operation: AutomaticOAuthRemoteOperation,
): AutomaticOAuthIncompatibleReason {
  switch (operation) {
    case "MCP authorization challenge": {
      return "invalid-authentication-response";
    }
    case "dynamic client registration": {
      return "invalid-registration";
    }
    case "authorization request": {
      return "unsupported-authorization";
    }
    default: {
      return "invalid-discovery-metadata";
    }
  }
}

function automaticOAuthRemoteFailure(
  operation: AutomaticOAuthRemoteOperation,
  error: unknown,
): McpAutomaticOAuthError {
  if (error instanceof McpAutomaticOAuthError) {
    return error;
  }
  if (error instanceof CustomConnectorNetworkError) {
    return new McpAutomaticOAuthError(
      { kind: "network", reason: "network-unavailable" },
      error.message,
      error,
    );
  }
  if (error instanceof McpOAuthUnattributedResponseError) {
    return new McpAutomaticOAuthError(
      { kind: "unknown", reason: "response-unattributed" },
      error.message,
      error,
    );
  }
  if (error instanceof RegistrationRejectedError) {
    return new McpAutomaticOAuthError(
      temporaryUpstreamStatus(error.status)
        ? { kind: "temporary", reason: "temporary-upstream" }
        : { kind: "incompatible", reason: "registration-rejected" },
      `MCP OAuth ${operation} failed`,
      error,
    );
  }
  if (error instanceof IssuerMismatchError || error instanceof ZodError) {
    return new McpAutomaticOAuthError(
      {
        kind: "incompatible",
        reason:
          operation === "dynamic client registration"
            ? "invalid-registration"
            : "invalid-discovery-metadata",
      },
      `MCP OAuth ${operation} returned incompatible metadata`,
      error,
    );
  }
  if (error instanceof McpOAuthUnsafeUrlError) {
    return new McpAutomaticOAuthError(
      { kind: "unsafe", reason: "unsafe-url" },
      `MCP OAuth ${operation} used an unsafe URL`,
      error,
    );
  }
  if (isTemporaryUpstreamError(error)) {
    return new McpAutomaticOAuthError(
      { kind: "temporary", reason: "temporary-upstream" },
      `MCP OAuth ${operation} is temporarily unavailable`,
      error,
    );
  }
  return new McpAutomaticOAuthError(
    {
      kind: "incompatible",
      reason: incompatibleRemoteFailureReason(operation),
    },
    `MCP OAuth ${operation} is not compatible with Automatic OAuth`,
    error,
  );
}

async function automaticOAuthRemote<T>(
  operation: AutomaticOAuthRemoteOperation,
  signal: AbortSignal,
  task: () => Promise<T>,
): Promise<T> {
  const result = await settle(task(), signal);
  if (!result.ok) {
    throw automaticOAuthRemoteFailure(operation, result.error);
  }
  return result.value;
}

function fetchWithSignal(
  signal: AbortSignal,
  fetchFn: FetchLike = mcpOAuthSafeFetch,
): FetchLike {
  return async (input, init) => {
    const requestSignal = new Request(input, init).signal;
    return await fetchFn(input, {
      ...init,
      signal: AbortSignal.any([requestSignal, signal]),
    });
  };
}

class AutomaticOAuthChallengeCaptured extends Error {
  readonly context: CapturedUnauthorizedContext;

  constructor(context: CapturedUnauthorizedContext) {
    super("MCP OAuth challenge captured");
    this.name = "AutomaticOAuthChallengeCaptured";
    this.context = context;
  }
}

interface CapturedUnauthorizedContext {
  readonly response: Response;
  readonly fetchFn: FetchLike;
}

async function probeAutomaticOAuthChallenge(
  endpoint: string,
  signal: AbortSignal,
  fetchFn?: FetchLike,
): Promise<
  | { readonly kind: "none"; readonly unattributed: false }
  | {
      readonly kind: "oauth";
      readonly context: CapturedUnauthorizedContext;
      readonly unattributed: boolean;
    }
> {
  let unattributed = false;
  const authProvider: AuthProvider = {
    token: () => {
      return Promise.resolve(undefined);
    },
    onUnauthorized: (context) => {
      return Promise.reject(new AutomaticOAuthChallengeCaptured(context));
    },
  };
  const transport = new StreamableHTTPClientTransport(new URL(endpoint), {
    authProvider,
    fetch: async (input, init) => {
      const fetched = await settle(
        fetchWithSignal(signal, fetchFn)(input, init),
      );
      if (fetched.ok) {
        return fetched.value;
      }
      const error = fetched.error;
      if (
        error instanceof McpOAuthUnattributedResponseError &&
        error.response.status === 401
      ) {
        // This unauthenticated resource probe only discovers a challenge. It
        // never parses token errors, retries a token POST or changes an account.
        unattributed = true;
        return error.response;
      }
      throw error;
    },
    onInsufficientScope: "throw",
  });
  const client = new Client({ name: "Okou", version: "1.0.0" });
  const connection = await settle(client.connect(transport), signal);
  await transport.close();
  signal.throwIfAborted();
  if (!connection.ok) {
    if (connection.error instanceof AutomaticOAuthChallengeCaptured) {
      return {
        kind: "oauth",
        context: connection.error.context,
        unattributed,
      };
    }
    throw connection.error;
  }
  return { kind: "none", unattributed: false };
}

function requiredHttpsUrl(value: string, field: string): string {
  const parsed = url().safeParse(value);
  if (!parsed.success) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-discovery-metadata" },
      `MCP OAuth ${field} must be a URL`,
    );
  }
  if (new URL(parsed.data).protocol !== "https:") {
    throw new McpAutomaticOAuthError(
      { kind: "unsafe", reason: "unsafe-url" },
      `MCP OAuth ${field} must use HTTPS`,
    );
  }
  return parsed.data;
}

function scopeTokens(scope: string | undefined): readonly string[] {
  if (!scope) {
    return [];
  }
  return [...new Set(scope.split(/\s+/u).filter(Boolean))];
}

function withOfflineAccessScope(
  scope: string | undefined,
  metadata: AuthorizationServerMetadata,
): string | undefined {
  // Omitted grant_types_supported defaults to authorization_code and implicit,
  // not refresh_token. AS-only scopes must not expand resource permissions.
  if (
    !scope ||
    !metadata.scopes_supported?.includes("offline_access") ||
    !metadata.grant_types_supported?.includes("refresh_token")
  ) {
    return scope;
  }
  return [...new Set([...scopeTokens(scope), "offline_access"])].join(" ");
}

function normalizeIssuerTrailingSlash(issuer: string): string {
  return issuer.endsWith("/") ? issuer.slice(0, -1) : issuer;
}

function issuersEquivalent(left: string, right: string): boolean {
  return (
    normalizeIssuerTrailingSlash(left) === normalizeIssuerTrailingSlash(right)
  );
}

function selectedScope(
  challengeScope: string | undefined,
  metadata: OAuthProtectedResourceMetadata | undefined,
  additionalScopes: readonly string[] = [],
): string | undefined {
  const discoveredScope =
    challengeScope || metadata?.scopes_supported?.join(" ");
  const scopes = scopeTokens([discoveredScope, ...additionalScopes].join(" "));
  return scopes.length > 0 ? scopes.join(" ") : undefined;
}

interface DiscoveredAutomaticOAuthAuthority {
  readonly challengeUnattributed: boolean;
  readonly issuer: string;
  readonly resource: string;
  readonly resourceMetadataUrl: string | null;
  readonly authorizationEndpoint: string;
  readonly tokenEndpoint: string;
  readonly authorizationResponseIssParameterSupported: boolean;
  readonly scope: string | undefined;
  readonly authorizationServerMetadata: AuthorizationServerMetadata;
}

async function discoverAutomaticOAuthResourceMetadata(
  args: {
    readonly fetchFn?: FetchLike;
    readonly endpoint: string;
    readonly resourceMetadataUrl: URL | null;
    readonly optional: boolean;
  },
  signal: AbortSignal,
): Promise<
  | {
      readonly kind: "found";
      readonly metadata: OAuthProtectedResourceMetadata;
    }
  | {
      readonly kind: "missing" | "unavailable";
      readonly error: McpAutomaticOAuthError;
    }
> {
  // Optional discovery must not hold an already-public connection indefinitely.
  // Keep its deadline separate from owner cancellation, which always propagates.
  const fetchFn = fetchWithSignal(
    args.optional
      ? AbortSignal.any([
          signal,
          AbortSignal.timeout(MCP_OPTIONAL_RESOURCE_DISCOVERY_TIMEOUT_MS),
        ])
      : signal,
    args.fetchFn,
  );
  const statuses: (number | undefined)[] = [];
  const discovered = await settle(
    discoverOAuthProtectedResourceMetadata(
      args.endpoint,
      args.resourceMetadataUrl
        ? { resourceMetadataUrl: args.resourceMetadataUrl }
        : undefined,
      async (input, init) => {
        // The SDK uses generic errors for HTTP discovery failures. Record the
        // fetch outcome to distinguish optional metadata from unexpected errors.
        const index = statuses.push(undefined) - 1;
        const response = await fetchFn(input, init);
        statuses[index] = response.status;
        return response;
      },
    ),
    signal,
  );
  signal.throwIfAborted();
  if (discovered.ok) {
    return { kind: "found", metadata: discovered.value };
  }
  const error = automaticOAuthRemoteFailure(
    "protected resource discovery",
    discovered.error,
  );
  const status = statuses.at(-1);
  if (
    error.kind !== "unsafe" &&
    statuses.length > 0 &&
    statuses.every((completedStatus) => {
      return completedStatus === 404;
    })
  ) {
    return { kind: "missing", error };
  }
  if (
    error.kind !== "unsafe" &&
    statuses.length > 0 &&
    (status === undefined ||
      status < 200 ||
      status >= 300 ||
      discovered.error instanceof SyntaxError ||
      discovered.error instanceof ZodError)
  ) {
    return { kind: "unavailable", error };
  }
  throw error;
}

async function validateDiscoveredAuthorizationServer(
  args: {
    readonly fetchFn: FetchLike;
    readonly advertisedIssuer: string;
    readonly resource: string;
    readonly resourceMetadataUrl: URL | null;
    readonly protectedResourceMetadata?: OAuthProtectedResourceMetadata;
    readonly challengeScope?: string;
    readonly additionalScopes?: readonly string[];
    readonly challengeUnattributed: boolean;
  },
  signal: AbortSignal,
): Promise<DiscoveredAutomaticOAuthAuthority> {
  const advertisedIssuer = requiredHttpsUrl(args.advertisedIssuer, "issuer");
  const authorizationServerMetadata = await automaticOAuthRemote(
    "authorization server discovery",
    signal,
    async () => {
      // Disable the SDK's asymmetric trailing-slash check and enforce our own
      // symmetric single-trailing-slash `issuersEquivalent` validation below.
      return await discoverAuthorizationServerMetadata(advertisedIssuer, {
        fetchFn: args.fetchFn,
        skipIssuerValidation: true,
      });
    },
  );
  if (!authorizationServerMetadata) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-discovery-metadata" },
      "MCP OAuth authorization server metadata was not found",
    );
  }
  const canonicalIssuer = requiredHttpsUrl(
    authorizationServerMetadata.issuer,
    "metadata issuer",
  );
  if (!issuersEquivalent(canonicalIssuer, advertisedIssuer)) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-discovery-metadata" },
      "MCP OAuth authorization server metadata issuer does not match",
    );
  }
  const authorizationEndpoint = await automaticOAuthRemote(
    "authorization endpoint validation",
    signal,
    async () => {
      return await Promise.resolve(
        validateMcpOAuthUrl(
          requiredHttpsUrl(
            authorizationServerMetadata.authorization_endpoint,
            "authorization endpoint",
          ),
        ),
      );
    },
  );
  const tokenEndpointValue = authorizationServerMetadata.token_endpoint;
  if (!tokenEndpointValue) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-discovery-metadata" },
      "MCP OAuth authorization server does not advertise a token endpoint",
    );
  }
  const tokenEndpoint = requiredHttpsUrl(tokenEndpointValue, "token endpoint");
  if (
    !authorizationServerMetadata.response_types_supported.includes("code") ||
    !authorizationServerMetadata.code_challenge_methods_supported?.includes(
      "S256",
    )
  ) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "unsupported-authorization" },
      "MCP OAuth authorization server does not support authorization code with PKCE S256",
    );
  }
  return {
    challengeUnattributed: args.challengeUnattributed,
    issuer: canonicalIssuer,
    resource: args.resource,
    resourceMetadataUrl: args.resourceMetadataUrl?.toString() ?? null,
    authorizationEndpoint,
    tokenEndpoint,
    authorizationResponseIssParameterSupported:
      authorizationServerMetadata.authorization_response_iss_parameter_supported ===
      true,
    scope: selectedScope(
      args.challengeScope,
      args.protectedResourceMetadata,
      args.additionalScopes,
    ),
    authorizationServerMetadata,
  };
}

function selectAdvertisedIssuer(
  advertisedIssuers: readonly string[] | undefined,
  preferredIssuer?: string,
): string | undefined {
  if (!advertisedIssuers?.length) {
    return undefined;
  }
  if (preferredIssuer) {
    const matching = advertisedIssuers.find((candidate) => {
      const parsed = safeSync(() => {
        return requiredHttpsUrl(candidate, "issuer");
      });
      return "ok" in parsed && issuersEquivalent(parsed.ok, preferredIssuer);
    });
    if (matching) {
      return matching;
    }
  }
  return advertisedIssuers[0];
}

async function discoverAutomaticOAuthAuthority(
  args: {
    readonly fetchFn?: FetchLike;
    readonly endpoint: string;
    readonly resourceMetadataUrl: URL | null;
    readonly protectedResourceMetadata: OAuthProtectedResourceMetadata;
    readonly preferredIssuer?: string;
    readonly challengeScope?: string;
    readonly additionalScopes?: readonly string[];
    readonly challengeUnattributed: boolean;
  },
  signal: AbortSignal,
): Promise<DiscoveredAutomaticOAuthAuthority> {
  const fetchFn = fetchWithSignal(signal, args.fetchFn);
  const { protectedResourceMetadata } = args;
  const resource = requiredHttpsUrl(
    protectedResourceMetadata.resource,
    "protected resource",
  );
  if (!mcpAutomaticOAuthResourceMatchesEndpoint(resource, args.endpoint)) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-discovery-metadata" },
      "MCP OAuth protected resource metadata does not match the connector endpoint",
    );
  }
  const advertisedIssuer = selectAdvertisedIssuer(
    protectedResourceMetadata.authorization_servers,
    args.preferredIssuer,
  );
  if (!advertisedIssuer) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-discovery-metadata" },
      "MCP OAuth protected resource metadata does not advertise an authorization server",
    );
  }
  return await validateDiscoveredAuthorizationServer(
    {
      fetchFn,
      advertisedIssuer,
      resource,
      resourceMetadataUrl: args.resourceMetadataUrl,
      protectedResourceMetadata,
      challengeScope: args.challengeScope,
      additionalScopes: args.additionalScopes,
      challengeUnattributed: args.challengeUnattributed,
    },
    signal,
  );
}

/**
 * External MCP 2025-03-26 compatibility: when a 401-challenged server omits
 * RFC 9728 `resource_metadata` and returns 404 for well-known PRM paths, fall
 * back to RFC 8414 discovery on the MCP endpoint's own origin (fail-closed if
 * the discovered issuer does not match that origin).
 */
async function discoverOriginFallbackAutomaticOAuthAuthority(
  args: {
    readonly fetchFn?: FetchLike;
    readonly endpoint: string;
    readonly challengeScope?: string;
    readonly additionalScopes?: readonly string[];
    readonly challengeUnattributed: boolean;
  },
  signal: AbortSignal,
): Promise<DiscoveredAutomaticOAuthAuthority> {
  const fetchFn = fetchWithSignal(signal, args.fetchFn);
  const origin = new URL("/", args.endpoint).origin;
  return await validateDiscoveredAuthorizationServer(
    {
      fetchFn,
      advertisedIssuer: origin,
      resource: resourceUrlFromServerUrl(args.endpoint).href,
      resourceMetadataUrl: null,
      challengeScope: args.challengeScope,
      additionalScopes: args.additionalScopes,
      challengeUnattributed: args.challengeUnattributed,
    },
    signal,
  );
}

export function mcpAutomaticOAuthResourceMatchesEndpoint(
  resource: string,
  endpoint: string,
): boolean {
  const resourceUrl = new URL(resource);
  return (
    resourceUrl.protocol === "https:" &&
    resourceUrl.username === "" &&
    resourceUrl.password === "" &&
    !resourceUrl.href.includes("#") &&
    checkResourceAllowed({
      requestedResource: resourceUrlFromServerUrl(endpoint),
      configuredResource: resourceUrl,
    })
  );
}

function automaticOAuthAuthorityChanged(
  authority: DiscoveredAutomaticOAuthAuthority,
  message: string,
): McpAutomaticOAuthError {
  return new McpAutomaticOAuthError(
    authority.challengeUnattributed
      ? { kind: "unknown", reason: "response-unattributed" }
      : { kind: "binding-drift", reason: "binding-drift" },
    authority.challengeUnattributed
      ? "MCP OAuth authority differs after an unattributed authentication challenge; check network access and retry explicitly"
      : message,
  );
}

function assertAutomaticOAuthAuthorityMatchesBinding(
  authority: DiscoveredAutomaticOAuthAuthority,
  binding: McpAutomaticOAuthBinding,
): void {
  // URL-equivalent metadata cannot replace the resource sent for this grant.
  if (
    new URL(authority.resource).href !== new URL(binding.resource).href ||
    authority.issuer !== binding.issuer ||
    authority.tokenEndpoint !== binding.tokenEndpoint
  ) {
    throw automaticOAuthAuthorityChanged(
      authority,
      "MCP OAuth token authority changed",
    );
  }
}

function supportedTokenAuthMethods(
  metadata: AuthorizationServerMetadata,
): readonly string[] {
  return metadata.token_endpoint_auth_methods_supported ?? [];
}

function registrationCoversScope(
  registration: McpAutomaticOAuthDcrRegistration,
  scope: string | undefined,
): boolean {
  // Per RFC 7591 §2, an omitted scope leaves scope selection to the AS.
  if (registration.registeredScopes.length === 0) {
    return true;
  }
  const registered = new Set(registration.registeredScopes);
  return scopeTokens(scope).every((item) => {
    return registered.has(item);
  });
}

function authorizationScopeForDcrRegistration(args: {
  readonly baseScope: string | undefined;
  readonly metadata: AuthorizationServerMetadata;
  readonly registration: McpAutomaticOAuthDcrRegistration | null;
}): string | undefined {
  if (
    args.registration !== null &&
    !registrationCoversScope(args.registration, "offline_access")
  ) {
    return args.baseScope;
  }
  return withOfflineAccessScope(args.baseScope, args.metadata);
}

function reusableDcrRegistration(args: {
  readonly registration: McpAutomaticOAuthDcrRegistration;
  readonly redirectUri: string;
  readonly scope: string | undefined;
}): boolean {
  const hasSecret = args.registration.hasClientSecret;
  const secretShapeMatches =
    args.registration.tokenEndpointAuthMethod === "none"
      ? !hasSecret
      : hasSecret;
  return (
    args.registration.redirectUri === args.redirectUri &&
    (args.registration.expiresAt === null ||
      args.registration.expiresAt > nowDate()) &&
    secretShapeMatches &&
    registrationCoversScope(args.registration, args.scope)
  );
}

type AutomaticOAuthClientSelection =
  | {
      readonly clientId: string;
      readonly tokenEndpointAuthMethod: "none";
      readonly registrationMethod: "cimd";
    }
  | {
      readonly clientId: string;
      readonly tokenEndpointAuthMethod:
        "none" | "client_secret_basic" | "client_secret_post";
      readonly registrationMethod: "dcr";
      readonly dcrRegistrationId: string;
    };

function dcrSelection(
  registration: McpAutomaticOAuthDcrRegistration,
): AutomaticOAuthClientSelection {
  return {
    clientId: registration.clientId,
    tokenEndpointAuthMethod: registration.tokenEndpointAuthMethod,
    registrationMethod: "dcr",
    dcrRegistrationId: registration.id,
  };
}

const dcrClientInformationSchema = object({
  client_id: string().min(1),
  client_secret: string()
    .nullable()
    .optional()
    .transform((value) => {
      return value === undefined || value === null || value === ""
        ? undefined
        : value;
    }),
  client_id_issued_at: number()
    .finite()
    .nonnegative()
    .nullable()
    .optional()
    .transform((value) => {
      return value ?? undefined;
    }),
  client_secret_expires_at: number()
    .finite()
    .nonnegative()
    .nullable()
    .optional()
    .transform((value) => {
      return value ?? undefined;
    }),
  token_endpoint_auth_method: tokenEndpointAuthMethodSchema
    .nullable()
    .optional()
    .transform((value) => {
      return value ?? undefined;
    }),
  scope: string()
    .nullable()
    .optional()
    .transform((value) => {
      return value === undefined || value === null || value.trim().length === 0
        ? undefined
        : value;
    }),
});

const DCR_ISSUE_CLOCK_SKEW_MS = 5 * 60 * 1000;
const DCR_MILLIS_ISSUE_AGE_MS = 24 * 60 * 60 * 1000;
const DCR_MILLIS_MAX_SECRET_LIFETIME_MS = 100 * 366 * 24 * 60 * 60 * 1000;

function persistableDcrTimestamp(value: Date): boolean {
  return Number.isFinite(value.getTime()) && value.getUTCFullYear() <= 9999;
}

function dcrRegistrationTimestamp(
  value: number,
  kind: "issued" | "expires",
  now: Date,
): Date | null {
  const seconds = new Date(value * 1000);
  if (persistableDcrTimestamp(seconds)) {
    return kind === "issued" &&
      seconds.getTime() > now.getTime() + DCR_ISSUE_CLOCK_SKEW_MS
      ? null
      : seconds;
  }

  // Some DCR servers return Unix milliseconds instead of RFC 7591 seconds.
  // Only reinterpret a value that cannot be persisted as seconds, and only
  // when the millisecond date is credible for a new registration.
  const milliseconds = new Date(value);
  if (!persistableDcrTimestamp(milliseconds)) {
    return null;
  }
  const time = milliseconds.getTime();
  if (kind === "issued") {
    return time >= now.getTime() - DCR_MILLIS_ISSUE_AGE_MS &&
      time <= now.getTime() + DCR_ISSUE_CLOCK_SKEW_MS
      ? milliseconds
      : null;
  }
  return time > now.getTime() &&
    time <= now.getTime() + DCR_MILLIS_MAX_SECRET_LIFETIME_MS
    ? milliseconds
    : null;
}

function dcrRegistrationTimes(client: {
  readonly client_id_issued_at?: number;
  readonly client_secret_expires_at?: number;
}): { readonly issuedAt: Date; readonly expiresAt: Date | null } {
  const now = nowDate();
  const issuedAt =
    client.client_id_issued_at === undefined
      ? now
      : dcrRegistrationTimestamp(client.client_id_issued_at, "issued", now);
  const expiresAt =
    client.client_secret_expires_at === undefined ||
    client.client_secret_expires_at === 0
      ? null
      : dcrRegistrationTimestamp(
          client.client_secret_expires_at,
          "expires",
          now,
        );
  if (
    issuedAt === null ||
    (client.client_secret_expires_at !== undefined &&
      client.client_secret_expires_at !== 0 &&
      expiresAt === null) ||
    (expiresAt !== null && expiresAt <= issuedAt)
  ) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-registration" },
      "MCP OAuth dynamic registration returned invalid lifetime values",
    );
  }
  return { issuedAt, expiresAt };
}

function dcrTokenAuthMethod(args: {
  readonly client: zInfer<typeof dcrClientInformationSchema>;
  readonly metadata: AuthorizationServerMetadata;
}): AutomaticOAuthClientSelection["tokenEndpointAuthMethod"] {
  const supportedMethods = supportedTokenAuthMethods(args.metadata);
  // RFC 7591 permits the server to replace requested per-client metadata.
  const registeredMethod = args.client.token_endpoint_auth_method;
  const selected =
    registeredMethod ??
    selectClientAuthMethod(args.client, [...supportedMethods]);
  if (
    (registeredMethod === undefined &&
      supportedMethods.length > 0 &&
      !supportedMethods.includes(selected)) ||
    (selected !== "none" && args.client.client_secret === undefined)
  ) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "invalid-registration" },
      "MCP OAuth dynamic registration returned incompatible client authentication",
    );
  }
  return selected;
}

async function registerDcrClient(
  args: {
    readonly fetchFn?: FetchLike;
    readonly issuer: string;
    readonly redirectUri: string;
    readonly scope: string | undefined;
    readonly metadata: AuthorizationServerMetadata;
    readonly clientMetadata: OAuthClientMetadata;
  },
  signal: AbortSignal,
): Promise<McpAutomaticOAuthDcrRegistrationInput> {
  const supportedMethods = supportedTokenAuthMethods(args.metadata);
  const requestedTokenAuthMethod = (
    ["client_secret_basic", "client_secret_post", "none"] as const
  ).find((method) => {
    return supportedMethods.includes(method);
  });
  const registrationEndpoint = args.metadata.registration_endpoint;
  if (!registrationEndpoint) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "registration-unavailable" },
      "MCP OAuth server requires a Custom OAuth app",
    );
  }
  const registrationUrl = requiredHttpsUrl(
    registrationEndpoint,
    "registration endpoint",
  );
  const submittedMetadata: OAuthClientMetadata = {
    ...(requestedTokenAuthMethod === undefined
      ? args.clientMetadata
      : {
          ...args.clientMetadata,
          token_endpoint_auth_method: requestedTokenAuthMethod,
        }),
    ...(args.scope === undefined ? {} : { scope: args.scope }),
  };
  const client = await automaticOAuthRemote(
    "dynamic client registration",
    signal,
    async () => {
      // Perform RFC 7591 registration directly so `dcrClientInformationSchema`
      // can normalize provider-emitted `null`/empty optional fields before
      // validation instead of letting the SDK's stricter schema reject them.
      const response = await fetchWithSignal(signal, args.fetchFn)(
        registrationUrl,
        {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(submittedMetadata),
        },
      );
      if (!response.ok) {
        throw new RegistrationRejectedError({
          status: response.status,
          body: await response.text(),
          submittedMetadata,
        });
      }
      return dcrClientInformationSchema.parse(await response.json());
    },
  );
  const tokenEndpointAuthMethod = dcrTokenAuthMethod({
    client,
    metadata: args.metadata,
  });
  signal.throwIfAborted();
  // Public (`none`) clients never send a client secret; discard any echoed
  // secret and its expiry so persisted rows satisfy token-auth invariants.
  const clientSecret =
    tokenEndpointAuthMethod === "none" ? undefined : client.client_secret;
  const times = dcrRegistrationTimes({
    client_id_issued_at: client.client_id_issued_at,
    client_secret_expires_at:
      tokenEndpointAuthMethod === "none"
        ? undefined
        : client.client_secret_expires_at,
  });
  return {
    issuer: args.issuer,
    clientId: client.client_id,
    clientSecret,
    tokenEndpointAuthMethod,
    registeredScopes: [...scopeTokens(client.scope ?? args.scope)],
    redirectUri: args.redirectUri,
    issuedAt: times.issuedAt,
    expiresAt: times.expiresAt,
  };
}

async function resolveAutomaticOAuthClient(
  args: {
    readonly fetchFn?: FetchLike;
    readonly dcrStore: McpAutomaticOAuthDcrPreparationStore;
    readonly issuer: string;
    readonly redirectUri: string;
    readonly scope: string | undefined;
    readonly metadata: AuthorizationServerMetadata;
    readonly cimdClientId: string;
    readonly dcrClientMetadata: OAuthClientMetadata;
  },
  signal: AbortSignal,
): Promise<{
  readonly client: AutomaticOAuthClientSelection;
  readonly requestedScope: string | undefined;
}> {
  const existing = await args.dcrStore.readByIssuer(args.issuer);
  const existingScope = authorizationScopeForDcrRegistration({
    baseScope: args.scope,
    metadata: args.metadata,
    registration: existing,
  });
  if (
    existing &&
    reusableDcrRegistration({
      registration: existing,
      redirectUri: args.redirectUri,
      scope: existingScope,
    })
  ) {
    return {
      client: dcrSelection(existing),
      requestedScope: existingScope,
    };
  }
  const preferredScope = withOfflineAccessScope(args.scope, args.metadata);
  if (args.metadata.client_id_metadata_document_supported === true) {
    return {
      client: {
        clientId: requiredHttpsUrl(args.cimdClientId, "Okou client ID"),
        tokenEndpointAuthMethod: "none",
        registrationMethod: "cimd",
      },
      requestedScope: preferredScope,
    };
  }
  if (!args.metadata.registration_endpoint) {
    throw new McpAutomaticOAuthError(
      { kind: "incompatible", reason: "registration-unavailable" },
      "MCP OAuth server requires a Custom OAuth app",
    );
  }
  if (existing) {
    const hasLinkedAccounts = await args.dcrStore.hasLinkedAccounts(
      existing.id,
    );
    const expired =
      existing.expiresAt !== null && existing.expiresAt <= nowDate();
    if (hasLinkedAccounts && !expired) {
      throw new McpAutomaticOAuthError(
        { kind: "incompatible", reason: "registration-conflict" },
        "Existing MCP OAuth registration is not compatible with the requested scopes",
      );
    }
  }
  // Remote registration runs outside any DB transaction. A concurrent
  // duplicate fails on the issuer unique constraint; a retry reuses it.
  const client = await registerDcrClient(
    { ...args, scope: preferredScope, clientMetadata: args.dcrClientMetadata },
    signal,
  );
  if (existing) {
    await args.dcrStore.retire(existing.id);
  }
  const created = await args.dcrStore.create(client, signal);
  return {
    client: dcrSelection(created),
    requestedScope: authorizationScopeForDcrRegistration({
      baseScope: args.scope,
      metadata: args.metadata,
      registration: created,
    }),
  };
}

export type McpAutomaticOAuthContext = {
  readonly issuer: string;
  readonly resource: string;
  readonly resourceMetadataUrl: string | null;
  readonly authorizationEndpoint: string;
  readonly tokenEndpoint: string;
  readonly authorizationResponseIssParameterSupported: boolean;
  readonly clientId: string;
  readonly tokenEndpointAuthMethod:
    "none" | "client_secret_basic" | "client_secret_post";
} & (
  | {
      readonly registrationMethod: "cimd";
      readonly dcrRegistrationId?: never;
    }
  | {
      readonly registrationMethod: "dcr";
      readonly dcrRegistrationId: string;
    }
);

export interface McpAutomaticOAuthAuthorization {
  readonly kind: "oauth";
  readonly authorizationUrl: string;
  readonly codeVerifier: string;
  readonly requestedScope: string | null;
  readonly context: McpAutomaticOAuthContext;
}

async function discoverCurrentAutomaticOAuthAuthority(
  args: {
    readonly endpoint: string;
    readonly binding: Pick<
      McpAutomaticOAuthBinding,
      "issuer" | "resourceMetadataUrl"
    >;
    readonly fetchFn?: FetchLike;
  },
  signal: AbortSignal,
): Promise<DiscoveredAutomaticOAuthAuthority> {
  const storedResourceMetadataUrl = args.binding.resourceMetadataUrl
    ? new URL(args.binding.resourceMetadataUrl)
    : null;
  const directDiscovered = await discoverAutomaticOAuthResourceMetadata(
    {
      endpoint: args.endpoint,
      resourceMetadataUrl: storedResourceMetadataUrl,
      optional: false,
      fetchFn: args.fetchFn,
    },
    signal,
  );
  if (directDiscovered.kind === "found") {
    return await discoverAutomaticOAuthAuthority(
      {
        endpoint: args.endpoint,
        fetchFn: args.fetchFn,
        resourceMetadataUrl: storedResourceMetadataUrl,
        protectedResourceMetadata: directDiscovered.metadata,
        preferredIssuer: args.binding.issuer,
        challengeUnattributed: false,
      },
      signal,
    );
  }
  if (directDiscovered.kind !== "missing") {
    throw directDiscovered.error;
  }
  const endpointOrigin = new URL("/", args.endpoint).origin;
  if (
    storedResourceMetadataUrl === null &&
    issuersEquivalent(args.binding.issuer, endpointOrigin)
  ) {
    const originFallback = await settle(
      discoverOriginFallbackAutomaticOAuthAuthority(
        {
          endpoint: args.endpoint,
          fetchFn: args.fetchFn,
          challengeUnattributed: false,
        },
        signal,
      ),
      signal,
    );
    if (originFallback.ok) {
      return originFallback.value;
    }
    if (
      !(originFallback.error instanceof McpAutomaticOAuthError) ||
      originFallback.error.reason !== "invalid-discovery-metadata"
    ) {
      throw originFallback.error;
    }
  }
  // Fall back to probing the MCP challenge only if the previously known PRM
  // URL returned 404 (for example, the server relocated its resource_metadata URL).
  const probe = await automaticOAuthRemote(
    "MCP authorization challenge",
    signal,
    async () => {
      return await probeAutomaticOAuthChallenge(
        args.endpoint,
        signal,
        args.fetchFn,
      );
    },
  );
  const parameters =
    probe.kind === "none"
      ? null
      : extractWWWAuthenticateParams(probe.context.response);
  const resourceMetadataUrl = parameters?.resourceMetadataUrl ?? null;
  const discovered = await discoverAutomaticOAuthResourceMetadata(
    {
      endpoint: args.endpoint,
      resourceMetadataUrl,
      optional: false,
      fetchFn: args.fetchFn,
    },
    signal,
  );
  if (discovered.kind === "found") {
    return await discoverAutomaticOAuthAuthority(
      {
        endpoint: args.endpoint,
        fetchFn: args.fetchFn,
        resourceMetadataUrl,
        protectedResourceMetadata: discovered.metadata,
        preferredIssuer: args.binding.issuer,
        challengeUnattributed: probe.unattributed,
      },
      signal,
    );
  }
  if (
    probe.kind === "oauth" &&
    resourceMetadataUrl === null &&
    discovered.kind === "missing"
  ) {
    return await discoverOriginFallbackAutomaticOAuthAuthority(
      {
        endpoint: args.endpoint,
        fetchFn: args.fetchFn,
        challengeUnattributed: probe.unattributed,
      },
      signal,
    );
  }
  throw discovered.error;
}

export async function prepareMcpAutomaticOAuthReauthorization(
  args: {
    readonly fetchFn?: FetchLike;
    readonly dcrStore: McpAutomaticOAuthDcrClientStore;
    readonly binding: McpAutomaticOAuthBinding;
    readonly endpoint: string;
    readonly redirectUri: string;
    readonly cimdClientId: string;
    readonly requestedScope: string;
    readonly state: string;
  },
  signal: AbortSignal,
): Promise<McpAutomaticOAuthAuthorization> {
  const authority = await discoverCurrentAutomaticOAuthAuthority(
    {
      endpoint: args.endpoint,
      binding: args.binding,
      fetchFn: args.fetchFn,
    },
    signal,
  );
  // Fresh consent cannot transfer a DCR client's credentials to another issuer.
  if (
    args.binding.registrationMethod === "dcr" &&
    args.binding.issuer !== authority.issuer
  ) {
    throw automaticOAuthAuthorityChanged(
      authority,
      "MCP OAuth dynamic registration belongs to a different issuer",
    );
  }
  const clientInformation = await boundClientInformation({
    ...args,
    context: boundClientContext(args.binding),
  });
  signal.throwIfAborted();
  const requestedScope = authorizationScopeForDcrRegistration({
    baseScope: args.requestedScope,
    metadata: authority.authorizationServerMetadata,
    registration:
      args.binding.registrationMethod === "dcr"
        ? args.binding.dcrRegistration
        : null,
  });
  const authorization = await automaticOAuthRemote(
    "authorization request",
    signal,
    async () => {
      return await startAuthorization(authority.issuer, {
        metadata: authority.authorizationServerMetadata,
        clientInformation,
        redirectUrl: args.redirectUri,
        scope: requestedScope,
        state: args.state,
        resource: authority.resource,
      });
    },
  );
  const contextBase = {
    issuer: authority.issuer,
    resource: authority.resource,
    resourceMetadataUrl: authority.resourceMetadataUrl,
    authorizationEndpoint: authority.authorizationEndpoint,
    tokenEndpoint: authority.tokenEndpoint,
    authorizationResponseIssParameterSupported:
      authority.authorizationResponseIssParameterSupported,
    clientId: args.binding.clientId,
    tokenEndpointAuthMethod: args.binding.tokenEndpointAuthMethod,
  } as const;
  const context: McpAutomaticOAuthContext =
    args.binding.registrationMethod === "dcr"
      ? {
          ...contextBase,
          registrationMethod: "dcr",
          dcrRegistrationId: args.binding.dcrRegistration.id,
        }
      : { ...contextBase, registrationMethod: "cimd" };
  return {
    kind: "oauth",
    authorizationUrl: authorization.authorizationUrl.toString(),
    codeVerifier: authorization.codeVerifier,
    requestedScope: requestedScope ?? null,
    context,
  };
}

export interface McpAutomaticNoAuth {
  readonly kind: "none";
  readonly discoveryUnavailable: boolean;
}

type AutomaticOAuthBoundClientContext = {
  readonly issuer: string;
  readonly clientId: string;
  readonly tokenEndpointAuthMethod:
    "none" | "client_secret_basic" | "client_secret_post";
} & (
  | {
      readonly registrationMethod: "cimd";
    }
  | {
      readonly registrationMethod: "dcr";
      readonly dcrRegistrationId: string;
    }
);

function automaticOAuthContext(
  authority: DiscoveredAutomaticOAuthAuthority,
  client: AutomaticOAuthClientSelection,
): McpAutomaticOAuthContext {
  return {
    issuer: authority.issuer,
    resource: authority.resource,
    resourceMetadataUrl: authority.resourceMetadataUrl,
    authorizationEndpoint: authority.authorizationEndpoint,
    tokenEndpoint: authority.tokenEndpoint,
    authorizationResponseIssParameterSupported:
      authority.authorizationResponseIssParameterSupported,
    ...client,
  };
}

async function resolveAuthorityAfterResourceDiscovery(
  args: {
    readonly endpoint: string;
    readonly fetchFn?: FetchLike;
    readonly resourceMetadataUrl: URL | null;
    readonly discovered: Awaited<
      ReturnType<typeof discoverAutomaticOAuthResourceMetadata>
    >;
    readonly probeKind: "none" | "oauth";
    readonly challengeScope?: string;
    readonly challengeUnattributed: boolean;
    readonly additionalScopes?: readonly string[];
  },
  signal: AbortSignal,
): Promise<DiscoveredAutomaticOAuthAuthority> {
  if (args.discovered.kind === "found") {
    return await discoverAutomaticOAuthAuthority(
      {
        endpoint: args.endpoint,
        fetchFn: args.fetchFn,
        resourceMetadataUrl: args.resourceMetadataUrl,
        protectedResourceMetadata: args.discovered.metadata,
        challengeScope: args.challengeScope,
        challengeUnattributed: args.challengeUnattributed,
        additionalScopes: args.additionalScopes,
      },
      signal,
    );
  }
  if (
    args.probeKind === "oauth" &&
    args.resourceMetadataUrl === null &&
    args.discovered.kind === "missing"
  ) {
    return await discoverOriginFallbackAutomaticOAuthAuthority(
      {
        endpoint: args.endpoint,
        fetchFn: args.fetchFn,
        challengeScope: args.challengeScope,
        challengeUnattributed: args.challengeUnattributed,
        additionalScopes: args.additionalScopes,
      },
      signal,
    );
  }
  throw args.discovered.error;
}

export async function prepareMcpAutomaticOAuthAuthorization(
  args: {
    readonly fetchFn?: FetchLike;
    readonly dcrStore: McpAutomaticOAuthDcrPreparationStore;
    readonly endpoint: string;
    readonly additionalScopes?: readonly string[];
    readonly hasOAuthAccount?: boolean;
    readonly authorizationPrompt?: string | null;
    readonly redirectUri: string;
    readonly state: string;
    readonly cimdClientId: string;
    readonly dcrClientMetadata: OAuthClientMetadata;
  },
  signal: AbortSignal,
): Promise<McpAutomaticOAuthAuthorization | McpAutomaticNoAuth> {
  const probe = await automaticOAuthRemote(
    "MCP authorization challenge",
    signal,
    async () => {
      return await probeAutomaticOAuthChallenge(
        args.endpoint,
        signal,
        args.fetchFn,
      );
    },
  );
  const challengeParameters =
    probe.kind === "none"
      ? null
      : extractWWWAuthenticateParams(probe.context.response);
  const resourceMetadataUrl = challengeParameters?.resourceMetadataUrl ?? null;
  const discovered = await discoverAutomaticOAuthResourceMetadata(
    {
      endpoint: args.endpoint,
      fetchFn: args.fetchFn,
      resourceMetadataUrl,
      optional: probe.kind === "none" && !args.additionalScopes?.length,
    },
    signal,
  );
  // Public access can survive unavailable or non-OAuth resource metadata.
  // Challenges, declared scopes and advertised OAuth still require validation.
  if (
    probe.kind === "none" &&
    !args.additionalScopes?.length &&
    (discovered.kind !== "found" ||
      !discovered.metadata.authorization_servers?.length)
  ) {
    if (discovered.kind === "missing" || !args.hasOAuthAccount) {
      return {
        kind: "none",
        discoveryUnavailable: discovered.kind !== "missing",
      };
    }
  }
  const authority = await resolveAuthorityAfterResourceDiscovery(
    {
      endpoint: args.endpoint,
      fetchFn: args.fetchFn,
      resourceMetadataUrl,
      discovered,
      probeKind: probe.kind,
      challengeScope: challengeParameters?.scope,
      challengeUnattributed: probe.unattributed,
      additionalScopes: args.additionalScopes,
    },
    signal,
  );
  const { client, requestedScope } = await resolveAutomaticOAuthClient(
    {
      ...args,
      issuer: authority.issuer,
      scope: authority.scope,
      metadata: authority.authorizationServerMetadata,
    },
    signal,
  );
  const clientInformation: OAuthClientInformationMixed = {
    client_id: client.clientId,
  };
  const authorization = await automaticOAuthRemote(
    "authorization request",
    signal,
    async () => {
      return await startAuthorization(authority.issuer, {
        metadata: authority.authorizationServerMetadata,
        clientInformation,
        redirectUrl: args.redirectUri,
        scope: requestedScope,
        state: args.state,
        resource: authority.resource,
      });
    },
  );
  if (args.authorizationPrompt === null) {
    authorization.authorizationUrl.searchParams.delete("prompt");
  } else if (args.authorizationPrompt !== undefined) {
    authorization.authorizationUrl.searchParams.set(
      "prompt",
      args.authorizationPrompt,
    );
  }
  return {
    kind: "oauth",
    authorizationUrl: authorization.authorizationUrl.toString(),
    codeVerifier: authorization.codeVerifier,
    requestedScope: requestedScope ?? null,
    context: automaticOAuthContext(authority, client),
  };
}

function frozenAuthorizationServerMetadata(
  context: Pick<
    McpAutomaticOAuthContext,
    | "issuer"
    | "authorizationEndpoint"
    | "tokenEndpoint"
    | "tokenEndpointAuthMethod"
    | "authorizationResponseIssParameterSupported"
  >,
): AuthorizationServerMetadata {
  return {
    issuer: context.issuer,
    authorization_endpoint: context.authorizationEndpoint,
    token_endpoint: context.tokenEndpoint,
    response_types_supported: ["code"],
    code_challenge_methods_supported: ["S256"],
    token_endpoint_auth_methods_supported: [context.tokenEndpointAuthMethod],
    authorization_response_iss_parameter_supported:
      context.authorizationResponseIssParameterSupported,
  };
}

async function boundClientInformation(args: {
  readonly dcrStore: McpAutomaticOAuthDcrClientStore;
  readonly context: AutomaticOAuthBoundClientContext;
}): Promise<OAuthClientInformationMixed> {
  if (args.context.registrationMethod === "cimd") {
    return { client_id: args.context.clientId };
  }
  const registration = await args.dcrStore.readBoundClient(
    args.context.dcrRegistrationId,
  );
  if (
    !registration ||
    registration.issuer !== args.context.issuer ||
    (registration.expiresAt !== null && registration.expiresAt <= nowDate())
  ) {
    throw new McpAutomaticOAuthError(
      { kind: "binding-drift", reason: "binding-drift" },
      "MCP OAuth dynamic registration changed",
    );
  }
  const clientSecret = registration.clientSecret;
  if (
    (registration.tokenEndpointAuthMethod === "none") !==
    (clientSecret === undefined)
  ) {
    throw new Error("MCP OAuth dynamic registration secret is inconsistent");
  }
  return {
    client_id: registration.clientId,
    ...(clientSecret ? { client_secret: clientSecret } : {}),
    token_endpoint_auth_method: registration.tokenEndpointAuthMethod,
  };
}

export interface McpAutomaticOAuthTokenResult {
  readonly accessToken: string;
  readonly refreshToken: string | null;
  readonly idToken: string | null;
  readonly expiresAt: Date | null;
  readonly scopes: readonly string[] | null;
  readonly userInfo: McpAutomaticOAuthUserInfo | null;
}

function automaticOAuthTokenResult(
  tokens: OAuthTokens,
): McpAutomaticOAuthTokenResult {
  const expiresIn = tokens.expires_in;
  return {
    accessToken: tokens.access_token,
    refreshToken: tokens.refresh_token ?? null,
    idToken: tokens.id_token ?? null,
    expiresAt:
      expiresIn === undefined
        ? null
        : new Date(nowDate().getTime() + expiresIn * 1000),
    scopes: tokens.scope === undefined ? null : scopeTokens(tokens.scope),
    userInfo: null,
  };
}

export async function exchangeMcpAutomaticOAuthCode(
  args: {
    readonly fetchFn?: FetchLike;
    readonly dcrStore: McpAutomaticOAuthDcrClientStore;
    readonly context: McpAutomaticOAuthContext;
    readonly redirectUri: string;
    readonly cimdClientId: string;
    readonly code: string;
    readonly iss: string | undefined;
    readonly codeVerifier: string;
  },
  signal: AbortSignal,
): Promise<McpAutomaticOAuthTokenResult> {
  const clientInformation = await boundClientInformation(args);
  signal.throwIfAborted();
  const exchanged = await settle(
    exchangeAuthorization(args.context.issuer, {
      metadata: frozenAuthorizationServerMetadata(args.context),
      clientInformation,
      authorizationCode: args.code,
      iss: args.iss,
      codeVerifier: args.codeVerifier,
      redirectUri: args.redirectUri,
      resource: args.context.resource,
      fetchFn: fetchWithSignal(signal, args.fetchFn),
    }),
    signal,
  );
  signal.throwIfAborted();
  if (!exchanged.ok) {
    if (
      isAutomaticOAuthInvalidClient(exchanged.error) ||
      isAutomaticOAuthInvalidGrant(exchanged.error)
    ) {
      throw exchanged.error;
    }
    throw automaticOAuthRemoteFailure(
      "authorization-code exchange",
      exchanged.error,
    );
  }
  const result = automaticOAuthTokenResult(exchanged.value);
  return {
    ...result,
    userInfo: await discoverMcpAutomaticOAuthUserInfo(
      {
        context: args.context,
        accessToken: result.accessToken,
        idToken: exchanged.value.id_token,
        fetchFn: args.fetchFn,
      },
      signal,
    ),
  };
}

export function mcpAutomaticOAuthIssuerMatches(
  context: McpAutomaticOAuthContext,
  iss: string | undefined,
): boolean {
  const validation = safeSync(() => {
    validateAuthorizationResponseIssuer({
      iss,
      expectedIssuer: context.issuer,
      issParameterSupported: context.authorizationResponseIssParameterSupported,
    });
  });
  if ("ok" in validation) {
    return true;
  }
  if (!(validation.error instanceof IssuerMismatchError)) {
    throw validation.error;
  }
  return false;
}

function boundClientContext(
  binding: McpAutomaticOAuthBinding,
): AutomaticOAuthBoundClientContext {
  const base = {
    issuer: binding.issuer,
    clientId: binding.clientId,
    tokenEndpointAuthMethod: binding.tokenEndpointAuthMethod,
  } as const;
  return binding.registrationMethod === "dcr"
    ? {
        ...base,
        registrationMethod: "dcr",
        dcrRegistrationId: binding.dcrRegistration.id,
      }
    : { ...base, registrationMethod: "cimd" };
}

export async function refreshMcpAutomaticOAuthToken(
  args: {
    readonly fetchFn?: FetchLike;
    readonly dcrStore: McpAutomaticOAuthDcrClientStore;
    readonly binding: McpAutomaticOAuthBinding;
    readonly endpoint: string;
    readonly redirectUri: string;
    readonly cimdClientId: string;
    readonly refreshToken: string;
  },
  signal: AbortSignal,
): Promise<McpAutomaticOAuthTokenResult> {
  const authority = await discoverCurrentAutomaticOAuthAuthority(
    {
      endpoint: args.endpoint,
      binding: args.binding,
      fetchFn: args.fetchFn,
    },
    signal,
  );
  assertAutomaticOAuthAuthorityMatchesBinding(authority, args.binding);
  const clientInformation = await boundClientInformation({
    ...args,
    context: boundClientContext(args.binding),
  });
  signal.throwIfAborted();
  const refreshed = await settle(
    refreshAuthorization(authority.issuer, {
      metadata: frozenAuthorizationServerMetadata({
        issuer: authority.issuer,
        authorizationEndpoint: authority.authorizationEndpoint,
        tokenEndpoint: authority.tokenEndpoint,
        tokenEndpointAuthMethod: args.binding.tokenEndpointAuthMethod,
        authorizationResponseIssParameterSupported:
          authority.authorizationResponseIssParameterSupported,
      }),
      clientInformation,
      refreshToken: args.refreshToken,
      resource: args.binding.resource,
      fetchFn: fetchWithSignal(signal, args.fetchFn),
    }),
    signal,
  );
  if (!refreshed.ok) {
    const error = refreshed.error;
    if (error instanceof OAuthError) {
      if (
        error.code === "server_error" ||
        error.code === "temporarily_unavailable"
      ) {
        throw new McpAutomaticOAuthError(
          { kind: "temporary", reason: "temporary-upstream" },
          "MCP OAuth token refresh is temporarily unavailable",
          error,
        );
      }
      throw error;
    }
    // Only the explicit authority/registration comparisons above establish
    // binding drift. A failed HTTP operation is not evidence of app revocation.
    throw automaticOAuthRemoteFailure("token refresh", error);
  }
  const result = automaticOAuthTokenResult(refreshed.value);
  return {
    ...result,
    userInfo: await discoverMcpAutomaticOAuthUserInfo(
      {
        context: {
          issuer: authority.issuer,
          authorizationEndpoint: authority.authorizationEndpoint,
          tokenEndpoint: authority.tokenEndpoint,
          clientId: args.binding.clientId,
        },
        accessToken: result.accessToken,
        idToken: refreshed.value.id_token,
        fetchFn: args.fetchFn,
        boundedForRefresh: true,
      },
      signal,
    ),
  };
}

export function isAutomaticOAuthInvalidClient(error: unknown): boolean {
  return error instanceof OAuthError && error.code === "invalid_client";
}

export function isAutomaticOAuthInvalidGrant(error: unknown): boolean {
  return error instanceof OAuthError && error.code === "invalid_grant";
}
