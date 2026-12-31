import { computed, type Computed } from "ccstate";

import {
  clerkInstrumentHandler,
  generateProtectedResourceMetadata,
  isClerkAuthInfo,
  matchResourceUrl,
  McpAuthError,
  type ClerkAuthInfo,
} from "@clerk/mcp-tools/hono";
import type { Context } from "hono";
import { decodeJwt } from "@clerk/backend/jwt";
import { createClerkClient, verifyToken } from "@clerk/backend";
import {
  ClerkAPIResponseError,
  isClerkAPIResponseError,
  TokenVerificationError,
  TokenVerificationErrorReason,
} from "@clerk/backend/errors";
import { verifyWebhook } from "@clerk/backend/webhooks";
import { delay } from "signal-timers";
import { array, number, object, string, url, enum as zEnum } from "zod";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { singleton } from "../../lib/singleton";
import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import {
  safeJsonParse,
  safeSync,
  settle,
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";

const L = logger("Clerk");

export interface ClerkOAuthIdentity {
  readonly userId: string;
  readonly orgId: string;
  readonly clientId: string;
  readonly scopes: readonly string[];
  readonly expiresAt: number;
}

const oauthClaimsSchema = object({
  sub: string().startsWith("user_").min(6),
  org_id: string().startsWith("org_").min(5),
  // Must fit the persisted MCP source contract before any input is accepted.
  client_id: string()
    .min(1)
    .max(2048)
    .refine((value) => {
      return value.trim().length > 0;
    }),
  exp: number(),
  scope: string().optional(),
  scp: array(string().min(1)).optional(),
});

// Clerk's reduced OAuth auth object omits the organization and expiration.
// Only decode the exact JWT the Clerk adapter has already authenticated.
function verifiedMcpIdentity(
  auth: ClerkAuthInfo,
  issuer: string,
  exclusiveResource?: string,
): ClerkOAuthIdentity | undefined {
  if (!isClerkOAuthAccessToken(auth.token)) {
    return undefined;
  }
  const decoded = safeSync(() => {
    return decodeJwt(auth.token).payload;
  });
  if ("error" in decoded || decoded.ok.iss !== issuer) {
    return undefined;
  }
  const { aud } = decoded.ok;
  const audiences = Array.isArray(aud) ? aud : [aud];
  if (
    exclusiveResource &&
    (audiences.length !== 1 || audiences[0] !== exclusiveResource)
  ) {
    return undefined;
  }
  const claims = oauthClaimsSchema.safeParse(decoded.ok);
  if (
    !claims.success ||
    claims.data.sub !== auth.extra.userId ||
    claims.data.client_id !== auth.clientId
  ) {
    return undefined;
  }
  return {
    userId: auth.extra.userId,
    orgId: claims.data.org_id,
    clientId: auth.clientId,
    scopes: auth.scopes,
    expiresAt: claims.data.exp,
  };
}

// Preserve the original authInfo object for Clerk's per-request attribution.
// The rest of the application only needs the MCP transport's structural fields.
export interface ClerkMcpGrant {
  readonly principal: ClerkOAuthIdentity;
  readonly authInfo: { token: string; clientId: string; scopes: string[] };
}

declare module "hono" {
  interface ContextVariableMap {
    clerkMcpGrant?: ClerkMcpGrant;
  }
}

export function matchClerkMcpResource(
  resources: string | readonly string[],
  requestUrl: string,
) {
  return matchResourceUrl(resources, requestUrl);
}

export function clerkMcpMetadata(
  resource: string,
  issuer: string,
  scopes: readonly string[],
) {
  return generateProtectedResourceMetadata({
    resourceUrl: resource,
    authServerUrl: issuer,
    properties: {
      resource_name: "Okou MCP",
      scopes_supported: [...scopes],
    },
  });
}

export async function serveClerkMcp(
  context: Context,
  options: {
    readonly resourceUrl: string;
    readonly issuer: string;
    readonly debug: boolean;
    readonly requireResourceBinding: boolean;
    readonly challengeScopes: readonly string[];
  },
  handler: () => Promise<Response>,
): Promise<Response | undefined> {
  const dispatch = clerkInstrumentHandler(
    async (_request, { authInfo }) => {
      if (isClerkAuthInfo(authInfo)) {
        const principal = verifiedMcpIdentity(
          authInfo,
          options.issuer,
          options.requireResourceBinding ? options.resourceUrl : undefined,
        );
        if (principal) {
          context.set("clerkMcpGrant", { principal, authInfo });
        }
      }
      return await handler();
    },
    {
      resourceUrl: options.resourceUrl,
      clerkClient: clerkSdk(),
      discoverable: false,
      challengeScopes: options.challengeScopes,
      // The Debug identity probe is not a second tool call.
      reporting: options.debug
        ? false
        : {
            identity: true,
            serverName: "okou",
            secretKey: env("CLERK_SECRET_KEY"),
          },
    },
  );
  const result = await settle(dispatch(context));
  if (result.ok) {
    return result.value;
  }
  if (result.error instanceof McpAuthError) {
    return undefined;
  }
  throw result.error;
}

const invalidOAuthTokenReasons: readonly string[] = Object.freeze([
  TokenVerificationErrorReason.TokenExpired,
  TokenVerificationErrorReason.TokenInvalid,
  TokenVerificationErrorReason.TokenInvalidAlgorithm,
  TokenVerificationErrorReason.TokenInvalidAuthorizedParties,
  TokenVerificationErrorReason.TokenInvalidSignature,
  TokenVerificationErrorReason.TokenNotActiveYet,
  TokenVerificationErrorReason.TokenIatInTheFuture,
  TokenVerificationErrorReason.TokenVerificationFailed,
  TokenVerificationErrorReason.JWKKidMismatch,
]);

export class ClerkOAuthVerificationUnavailableError extends Error {
  constructor() {
    super("OAuth verification is temporarily unavailable");
    this.name = "ClerkOAuthVerificationUnavailableError";
  }
}

const jwtHeaderTypSchema = object({ typ: string() });

/** Choose a verifier only; an untrusted JWT header never authorizes a request. */
export function isClerkOAuthAccessToken(token: string): boolean {
  const dot = token.indexOf(".");
  if (dot <= 0) {
    return false;
  }
  const parsed = jwtHeaderTypSchema.safeParse(
    safeJsonParse(
      Buffer.from(token.slice(0, dot), "base64url").toString("utf8"),
    ),
  );
  return (
    parsed.success &&
    ["at+jwt", "application/at+jwt"].includes(parsed.data.typ.toLowerCase())
  );
}

/** Use the signed OAuth claims because the provider's reduced token wrapper omits the organization. */
export async function verifyClerkOAuthAccessToken(
  token: string,
  config: {
    readonly resource: string;
    readonly requireResourceBinding?: boolean;
  },
): Promise<ClerkOAuthIdentity | undefined> {
  const verified = await settle(
    verifyToken(token, {
      secretKey: env("CLERK_SECRET_KEY"),
      audience: config.resource,
      headerType: ["at+jwt", "application/at+jwt"],
    }),
  );
  if (!verified.ok) {
    if (
      verified.error instanceof TokenVerificationError &&
      invalidOAuthTokenReasons.includes(verified.error.reason)
    ) {
      return undefined;
    }
    // Key-service and configuration failures do not mean invalid credentials.
    throw new ClerkOAuthVerificationUnavailableError();
  }
  // Clerk accepts omitted audiences for legacy clients. A delegated identity
  // check must only accept grants addressed exclusively to its own resource.
  if (config.requireResourceBinding) {
    const issuer = env("MCP_OAUTH_ISSUER");
    if (!issuer) {
      throw new ClerkOAuthVerificationUnavailableError();
    }
    const { aud, iss } = verified.value;
    const audiences = Array.isArray(aud) ? aud : [aud];
    if (
      iss !== issuer ||
      audiences.length !== 1 ||
      audiences[0] !== config.resource
    ) {
      return undefined;
    }
  }
  const parsed = oauthClaimsSchema.safeParse(verified.value);
  if (!parsed.success) {
    return undefined;
  }
  const {
    sub,
    org_id: orgId,
    client_id: clientId,
    scope,
    scp,
    exp,
  } = parsed.data;
  const scopes = scp ?? scope?.split(" ") ?? [];
  return {
    userId: sub,
    orgId,
    clientId,
    scopes,
    expiresAt: exp,
  };
}

/**
 * Clerk gateway. This module is the only place `@clerk/backend` is resolved:
 * it belongs to `tsconfig.gateways.json`, so the SDK declaration surface is
 * parsed once in that small program instead of inside the core one, which is
 * what sets the CI peak RSS for apps/api (same move as `@aws-sdk/*` in
 * PR #25714).
 *
 * Everything exported below is an application-owned type; that is what keeps the
 * emitted `.d.ts` free of Clerk types. The mirrored client covers exactly the
 * surface callers use today - widening it is fine, naming a Clerk type in an
 * exported signature is not.
 */

export interface ClerkPaginated<T> {
  readonly data: readonly T[];
  readonly totalCount: number;
}

export interface ClerkEmailAddress {
  readonly verification?: { readonly status: string } | null;
  readonly id: string;
  readonly emailAddress: string;
}

export interface ClerkUser {
  readonly id: string;
  readonly externalId?: string | null;
  readonly createdAt?: number;
  readonly banned?: boolean;
  readonly emailAddresses: readonly ClerkEmailAddress[];
  readonly primaryEmailAddressId: string | null;
  readonly firstName: string | null;
  readonly lastName: string | null;
  readonly username: string | null;
  readonly imageUrl: string;
  readonly privateMetadata: Record<string, unknown>;
}

export interface ClerkOrganization {
  readonly id: string;
  readonly name: string;
  readonly slug: string | null;
  readonly imageUrl: string;
  readonly hasImage: boolean;
  readonly createdAt: number;
  readonly createdBy?: string;
}

export interface ClerkOrganizationMembershipPublicUserData {
  readonly userId: string;
}

export interface ClerkOrganizationMembership {
  readonly id: string;
  readonly role: string;
  readonly createdAt: number;
  readonly organization: ClerkOrganization;
  readonly publicUserData?: ClerkOrganizationMembershipPublicUserData | null;
}

export interface ClerkOrganizationInvitation {
  readonly id: string;
  readonly emailAddress: string;
  readonly role: string;
  readonly createdAt: number;
}

export type ClerkOrganizationInvitationStatus =
  "pending" | "accepted" | "revoked" | "expired";

export interface ClerkUsersApi {
  createUser(params: {
    externalId: string;
    emailAddress: string[];
    skipPasswordRequirement: boolean;
    legalAcceptedAt: Date;
    privateMetadata: Record<string, unknown>;
  }): Promise<ClerkUser>;
  getUser(
    userId: string,
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<ClerkUser>;
  getUserList(
    params?: {
      userId?: string[];
      emailAddress?: string[];
      externalId?: string[];
      limit?: number;
      offset?: number;
    },
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<ClerkPaginated<ClerkUser>>;
  getOrganizationMembershipList(
    params: {
      userId: string;
      limit?: number;
      offset?: number;
    },
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<ClerkPaginated<ClerkOrganizationMembership>>;
  updateUserMetadata(
    userId: string,
    params: {
      publicMetadata?: Record<string, unknown>;
      privateMetadata?: Record<string, unknown>;
    },
  ): Promise<ClerkUser>;
}

export interface ClerkOrganizationsApi {
  createOrganization(params: {
    name: string;
    slug: string;
    createdBy: string;
  }): Promise<ClerkOrganization>;
  getOrganization(
    params: { organizationId: string } | { slug: string },
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<ClerkOrganization & { readonly maxAllowedMemberships: number }>;
  getOrganizationMembershipList(
    params: {
      organizationId: string;
      query?: string;
      emailAddress?: string[];
      userId?: string[];
      limit?: number;
      offset?: number;
    },
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<ClerkPaginated<ClerkOrganizationMembership>>;
  getOrganizationInvitationList(
    params: {
      organizationId: string;
      status?: ClerkOrganizationInvitationStatus[];
      limit?: number;
      offset?: number;
    },
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<ClerkPaginated<ClerkOrganizationInvitation>>;
  createOrganizationInvitation(params: {
    organizationId: string;
    emailAddress: string;
    inviterUserId?: string;
    role: string;
    redirectUrl?: string;
    expiresInDays?: number;
    privateMetadata?: Record<string, unknown>;
  }): Promise<ClerkOrganizationInvitation>;
  revokeOrganizationInvitation(params: {
    organizationId: string;
    invitationId: string;
    requestingUserId?: string;
  }): Promise<ClerkOrganizationInvitation>;
  updateOrganizationMembership(params: {
    organizationId: string;
    userId: string;
    role: string;
  }): Promise<ClerkOrganizationMembership>;
  deleteOrganizationMembership(params: {
    organizationId: string;
    userId: string;
  }): Promise<ClerkOrganizationMembership>;
  updateOrganization(
    organizationId: string,
    params: { name?: string; maxAllowedMemberships?: number },
  ): Promise<ClerkOrganization & { readonly maxAllowedMemberships: number }>;
  updateOrganizationLogo(
    organizationId: string,
    params: { file: Blob | File; uploaderUserId?: string },
  ): Promise<ClerkOrganization>;
  deleteOrganization(organizationId: string): Promise<ClerkOrganization>;
}

export interface ClerkSessionsApi {
  getSession(
    sessionId: string,
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<{
    readonly id: string;
    readonly userId: string;
    readonly status: string;
    readonly expireAt: number;
    readonly lastActiveOrganizationId?: string | null;
  }>;
}

export interface ClerkClient {
  readonly sessions: ClerkSessionsApi;
  readonly users: ClerkUsersApi;
  readonly organizations: ClerkOrganizationsApi;
  readonly blocklistIdentifiers: {
    getBlocklistIdentifierList(
      params: { limit: number; offset: number },
      context?: ClerkReadContext,
      signal?: AbortSignal,
    ): Promise<ClerkPaginated<{ readonly identifier: string }>>;
  };
}

export interface ClerkRateLimit {
  readonly retryAfterSeconds: number;
}

export class ClerkRateLimitError extends Error implements ClerkRateLimit {
  readonly retryAfterSeconds: number;

  constructor(message: string, retryAfterSeconds?: number) {
    super(message);
    this.name = "ClerkRateLimitError";
    this.retryAfterSeconds = normalizeRetryAfterSeconds(retryAfterSeconds);
  }
}

const CLERK_READ_MAX_ATTEMPTS = 3;
const CLERK_READ_MAX_TOTAL_DELAY_MS = 15_000;
const CLERK_READ_MAX_JITTER_MS = 250;
const CLERK_READ_PROVIDER_UNAVAILABLE_DELAY_MS = 1000;

export interface ClerkReadUnavailable {
  readonly providerStatus: number | null;
  readonly failureClass:
    | "transient_read_exhausted"
    | "transport_read_exhausted"
    | "deadline_exceeded";
}

class ClerkReadUnavailableError extends Error implements ClerkReadUnavailable {
  readonly failureClass: ClerkReadUnavailable["failureClass"];

  constructor(
    readonly providerStatus: number | null,
    cause: unknown,
    failureClass?: ClerkReadUnavailable["failureClass"],
  ) {
    super("Clerk read is temporarily unavailable", { cause });
    this.name = "ClerkReadUnavailableError";
    this.failureClass =
      failureClass ??
      (providerStatus === null
        ? "transport_read_exhausted"
        : "transient_read_exhausted");
  }
}

const computerUseSessionSchema = object({
  id: string(),
  user_id: string(),
  status: string(),
});
const computerUseMembershipsSchema = object({
  data: array(
    object({
      public_user_data: object({ user_id: string() }).nullish(),
    }),
  ),
});

async function readClerkAuthorityResource(
  path: string,
  signal: AbortSignal,
): Promise<unknown> {
  const fetched = await settle(
    accept(
      fetch(`https://api.clerk.com/v1/${path}`, {
        headers: {
          Authorization: `Bearer ${env("CLERK_SECRET_KEY")}`,
          // Match the response version of the pinned backend SDK.
          "Clerk-API-Version": "2026-05-12",
        },
        signal,
      }),
      [200, 404, 429],
    ),
    signal,
  );
  if (!fetched.ok) {
    if (fetched.error instanceof HttpStatusError) {
      const response = fetched.error.response;
      if (response.body) {
        startUntrackedBestEffortCleanup(response.body.cancel());
      }
      // Use the existing retry policy without retaining the provider's body.
      if (response.status >= 500 && response.status <= 599) {
        throw new ClerkAPIResponseError("Clerk authority read failed", {
          status: response.status,
          data: [],
        });
      }
    }
    throw fetched.error;
  }
  const response = fetched.value;
  if (response.status !== 200) {
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    if (response.status === 404) {
      return undefined;
    }
    throw new ClerkRateLimitError(
      "Clerk authority read is rate limited",
      Number(response.headers.get("Retry-After")),
    );
  }
  return await response.json();
}

const oauthApplicationListSchema = object({
  data: array(object({ client_id: string(), name: string() })),
});

export async function clerkOAuthApplicationName(
  clientId: string,
  signal: AbortSignal,
): Promise<string | undefined> {
  const query = new URLSearchParams({ name_query: clientId });
  const result = await readClerkAuthorityResource(
    `oauth_applications?${query}`,
    signal,
  );
  signal.throwIfAborted();
  // Clerk also matches substrings of the name. Only an exact ID identifies the client.
  return oauthApplicationListSchema.parse(result).data.find((app) => {
    return app.client_id === clientId;
  })?.name;
}

const invitationAuthoritySchema = object({
  id: string().min(1),
  organization_id: string().min(1),
  status: zEnum(["pending", "accepted", "revoked", "expired"]),
  expires_at: number().int().nonnegative().max(8_640_000_000_000_000),
});

async function withClerkAuthorityDeadline<T>(
  read: (readSignal: AbortSignal) => Promise<T>,
  signal: AbortSignal,
): Promise<T> {
  // Claims and stop have a five-second client budget. Leave room for DB and transport.
  const deadline = AbortSignal.timeout(3000);
  const readSignal = AbortSignal.any([signal, deadline]);
  const result = await settleIncludingAbort(() => {
    return read(readSignal);
  });
  // Caller cancellation remains cancellation; only our owned deadline becomes 503.
  signal.throwIfAborted();
  if (deadline.aborted) {
    throw new ClerkReadUnavailableError(
      null,
      deadline.reason,
      "deadline_exceeded",
    );
  }
  if (!result.ok) {
    throw result.error;
  }
  return result.value;
}

async function hasClerkComputerUseMembership(
  identity: { readonly userId: string; readonly orgId: string },
  context: ClerkReadContext,
  readSignal: AbortSignal,
): Promise<boolean> {
  const query = new URLSearchParams({ user_id: identity.userId, limit: "1" });
  const membershipsBody = await retryClerkRead(
    () => {
      return readClerkAuthorityResource(
        `organizations/${encodeURIComponent(identity.orgId)}/memberships?${query}`,
        readSignal,
      );
    },
    context,
    readSignal,
  );
  if (membershipsBody === undefined) {
    return false;
  }
  return computerUseMembershipsSchema
    .parse(membershipsBody)
    .data.some((member) => {
      return member.public_user_data?.user_id === identity.userId;
    });
}

/** Exact point read; provider-owned expiry is never inferred from local creation time. */
export async function readClerkInvitationAuthority(
  orgId: string,
  invitationId: string,
  signal: AbortSignal,
) {
  return await withClerkAuthorityDeadline(async (readSignal) => {
    const fetched = await settle(
      readClerkAuthorityResource(
        `organizations/${encodeURIComponent(orgId)}/invitations/${encodeURIComponent(invitationId)}`,
        readSignal,
      ),
      readSignal,
    );
    if (!fetched.ok) {
      const retry = clerkReadRetry(fetched.error);
      if (retry) {
        throw new ClerkReadUnavailableError(
          retry.providerStatus,
          fetched.error,
        );
      }
      throw fetched.error;
    }
    if (fetched.value === undefined) {
      return undefined;
    }
    const invitation = invitationAuthoritySchema.parse(fetched.value);
    if (
      invitation.id !== invitationId ||
      invitation.organization_id !== orgId
    ) {
      throw new Error("Clerk invitation has different ownership");
    }
    return {
      status: invitation.status,
      expiresAt: new Date(invitation.expires_at).toISOString(),
    };
  }, signal);
}

/** The SDK cannot cancel reads; these authority reads share a real HTTP deadline. */
export async function verifyClerkComputerUseMembership(
  identity: {
    readonly userId: string;
    readonly orgId: string;
  },
  signal: AbortSignal,
): Promise<boolean> {
  return await withClerkAuthorityDeadline((readSignal) => {
    return hasClerkComputerUseMembership(
      identity,
      createClerkReadContext(),
      readSignal,
    );
  }, signal);
}

/** The SDK cannot cancel reads; these two authority reads share a real HTTP deadline. */
export async function verifyClerkComputerUseSession(
  identity: {
    readonly userId: string;
    readonly orgId: string;
    readonly sessionId: string;
  },
  signal: AbortSignal,
): Promise<boolean> {
  return await withClerkAuthorityDeadline(async (readSignal) => {
    const context = createClerkReadContext();
    const sessionBody = await retryClerkRead(
      () => {
        return readClerkAuthorityResource(
          `sessions/${encodeURIComponent(identity.sessionId)}`,
          readSignal,
        );
      },
      context,
      readSignal,
    );
    if (sessionBody === undefined) {
      return false;
    }
    const session = computerUseSessionSchema.parse(sessionBody);
    if (
      session.id !== identity.sessionId ||
      session.user_id !== identity.userId ||
      session.status !== "active"
    ) {
      return false;
    }
    return await hasClerkComputerUseMembership(identity, context, readSignal);
  }, signal);
}

export interface ClerkReadContext {
  readonly remainingDelayMs: () => number;
}

export function createClerkReadContext(
  currentTimeMs: () => number = Date.now,
): ClerkReadContext {
  const deadlineAtMs = currentTimeMs() + CLERK_READ_MAX_TOTAL_DELAY_MS;
  return {
    remainingDelayMs: () => {
      return Math.max(0, deadlineAtMs - currentTimeMs());
    },
  };
}

function normalizeRetryAfterSeconds(value: number | undefined): number {
  return typeof value === "number" && Number.isFinite(value)
    ? Math.max(1, Math.ceil(value))
    : 1;
}

export function clerkRateLimit(error: unknown): ClerkRateLimit | null {
  if (error instanceof ClerkRateLimitError) {
    return error;
  }
  if (!isClerkAPIResponseError(error) || error.status !== 429) {
    return null;
  }
  return {
    retryAfterSeconds: normalizeRetryAfterSeconds(error.retryAfter),
  };
}

export function clerkReadUnavailable(
  error: unknown,
): ClerkReadUnavailable | null {
  return error instanceof ClerkReadUnavailableError ? error : null;
}

export function isClerkResourceNotFound(error: unknown): boolean {
  return isClerkAPIResponseError(error) && error.status === 404;
}

export function clerkOrganizationLogoRejection(
  error: unknown,
): "decode_failed" | "unsupported_type" | "invalid_body" | null {
  if (
    !isClerkAPIResponseError(error) ||
    error.status !== 400 ||
    error.errors.length !== 1 ||
    error.errors[0]?.code !== "request_body_invalid"
  ) {
    return null;
  }

  // Clerk uses the same code for both image errors and malformed requests.
  switch (error.errors[0].message) {
    case "Image decode error": {
      return "decode_failed";
    }
    case "Unsupported image type": {
      return "unsupported_type";
    }
    default: {
      return "invalid_body";
    }
  }
}

export function hasClerkMembershipQuotaError(
  errors: readonly { readonly code: string }[],
): boolean {
  return errors.some(({ code }) => {
    return code === "organization_membership_quota_exceeded";
  });
}

export function isClerkOrganizationMemberLimitReached(error: unknown): boolean {
  return (
    isClerkAPIResponseError(error) &&
    error.status === 403 &&
    hasClerkMembershipQuotaError(error.errors)
  );
}

export function isClerkInvitationNotPending(error: unknown): boolean {
  return (
    isClerkAPIResponseError(error) &&
    error.status === 404 &&
    error.errors.length === 1 &&
    error.errors[0]?.code === "organization_invitation_not_pending"
  );
}

export function isClerkInvitationEmailFormatError(error: unknown): boolean {
  return (
    isClerkAPIResponseError(error) &&
    error.status === 422 &&
    error.errors.length > 0 &&
    // The format code is shared by other parameters; handle only the email refusal.
    error.errors.every(({ code, longMessage }) => {
      return (
        code === "form_param_format_invalid" &&
        longMessage === "Email address must be a valid email address."
      );
    })
  );
}

/** Only explicit identifier refusals are safety verdicts; outages remain errors. */
export function isClerkEmailSignupRejected(error: unknown): boolean {
  return (
    isClerkAPIResponseError(error) &&
    error.status === 403 &&
    error.errors.some(({ code }) => {
      return code === "not_allowed_access";
    })
  );
}

export function isClerkUniqueIdentifierConflict(error: unknown): boolean {
  return (
    isClerkAPIResponseError(error) &&
    error.status === 422 &&
    error.errors.some(({ code }) => {
      return code === "form_identifier_exists";
    })
  );
}

export type ClerkOrganizationInvitationConflict =
  "already_member" | "already_invited";

/**
 * Clerk rejects an invitation when the address is already a member or still
 * has an active invitation. Keep this narrower than a general Clerk 4xx so
 * configuration, authorization, and unrecognized validation failures remain server errors.
 */
export function clerkOrganizationInvitationConflict(
  error: unknown,
): ClerkOrganizationInvitationConflict | null {
  if (
    !isClerkAPIResponseError(error) ||
    (error.status !== 400 && error.status !== 409 && error.status !== 422)
  ) {
    return null;
  }
  if (
    error.errors.some(({ code }) => {
      return code === "already_a_member_in_organization";
    })
  ) {
    return "already_member";
  }
  if (
    error.errors.some(({ code }) => {
      return (
        code === "duplicate_record" ||
        code === "organization_invitation_not_unique"
      );
    })
  ) {
    return "already_invited";
  }
  return null;
}

interface ClerkReadRetry {
  readonly delayMs: number;
  readonly providerStatus: number | null;
}

function isClerkTransportErrorMessage(message: unknown): boolean {
  return message === "fetch failed" || message === "terminated";
}

function clerkReadRetry(error: unknown): ClerkReadRetry | null {
  // Cancellable REST reads expose the same native failure that the SDK wraps below.
  if (
    error instanceof TypeError &&
    isClerkTransportErrorMessage(error.message)
  ) {
    return {
      delayMs: CLERK_READ_PROVIDER_UNAVAILABLE_DELAY_MS,
      providerStatus: null,
    };
  }
  if (error instanceof HttpStatusError) {
    const { status } = error.response;
    return status >= 500 && status <= 599
      ? {
          delayMs: CLERK_READ_PROVIDER_UNAVAILABLE_DELAY_MS,
          providerStatus: status,
        }
      : null;
  }
  if (!isClerkAPIResponseError(error)) {
    return null;
  }

  // Clerk 3.13.1 wraps fetch/body transport failures without a status. Its catch
  // also wraps parsing errors, so only observed singleton transport signatures retry.
  if (
    error.status === undefined &&
    Array.isArray(error.errors) &&
    error.errors.length === 1 &&
    error.errors[0]?.code === "unexpected_error" &&
    isClerkTransportErrorMessage(error.errors[0]?.message)
  ) {
    return {
      delayMs: CLERK_READ_PROVIDER_UNAVAILABLE_DELAY_MS,
      providerStatus: null,
    };
  }

  if (
    !Number.isInteger(error.status) ||
    error.status < 500 ||
    error.status > 599
  ) {
    return null;
  }

  return {
    delayMs: CLERK_READ_PROVIDER_UNAVAILABLE_DELAY_MS,
    providerStatus: error.status,
  };
}

/** Retry Clerk 5xx/transport reads; rate limits surface without another request. */
export async function retryClerkRead<T>(
  read: () => Promise<T>,
  context: ClerkReadContext = createClerkReadContext(),
  signal: AbortSignal = new AbortController().signal,
): Promise<T> {
  let totalDelayMs = 0;
  for (let attempt = 1; ; attempt += 1) {
    signal.throwIfAborted();
    const result = await settle(read(), signal);
    if (result.ok) {
      return result.value;
    }

    const retry = clerkReadRetry(result.error);
    if (!retry) {
      throw result.error;
    }
    if (attempt >= CLERK_READ_MAX_ATTEMPTS) {
      throw new ClerkReadUnavailableError(retry.providerStatus, result.error);
    }

    const remainingDelayMs = Math.min(
      CLERK_READ_MAX_TOTAL_DELAY_MS - totalDelayMs,
      context.remainingDelayMs(),
    );
    if (retry.delayMs > remainingDelayMs) {
      throw new ClerkReadUnavailableError(retry.providerStatus, result.error);
    }
    const jitterBudgetMs = Math.min(
      CLERK_READ_MAX_JITTER_MS,
      remainingDelayMs - retry.delayMs,
    );
    const jitterMs = Math.floor(Math.random() * (jitterBudgetMs + 1));
    const waitMs = retry.delayMs + jitterMs;
    await delay(waitMs, { signal });
    totalDelayMs += waitMs;
  }
}

/** Session identity as the API models it, independent of Clerk's auth object. */
export interface ClerkSessionIdentity {
  readonly recentlyVerified: boolean;
  readonly userId: string;
  readonly sessionId: string | null;
  readonly orgId: string | null;
  readonly orgRole: string | null;
}

export interface ClerkSessionAuthentication {
  readonly identity: ClerkSessionIdentity | null;
  readonly tokenExpired?: boolean;
}

/** The only two fields the Clerk webhook route reads off an event. */
export interface ClerkWebhookEvent {
  readonly type: string;
  readonly data: unknown;
}

const clerkSdk = singleton(() => {
  return createClerkClient({
    secretKey: env("CLERK_SECRET_KEY"),
    publishableKey: env("CLERK_PUBLISHABLE_KEY"),
  });
});

function bindClerkRead<P, R>(fn: (params: P) => Promise<R>) {
  return (
    params: P,
    context?: ClerkReadContext,
    signal?: AbortSignal,
  ): Promise<R> => {
    return retryClerkRead(
      () => {
        return fn(params);
      },
      context ?? createClerkReadContext(),
      signal ?? new AbortController().signal,
    );
  };
}

const clerkClient = singleton((): ClerkClient => {
  const sdk = clerkSdk();
  return {
    sessions: {
      getSession: bindClerkRead(sdk.sessions.getSession.bind(sdk.sessions)),
    },
    users: {
      createUser: sdk.users.createUser.bind(sdk.users),
      getUser: bindClerkRead(sdk.users.getUser.bind(sdk.users)),
      getUserList: (params, context, signal) => {
        return retryClerkRead(
          () => {
            return sdk.users.getUserList(params);
          },
          context ?? createClerkReadContext(),
          signal ?? new AbortController().signal,
        );
      },
      getOrganizationMembershipList: bindClerkRead(
        sdk.users.getOrganizationMembershipList.bind(sdk.users),
      ),
      updateUserMetadata: sdk.users.updateUserMetadata.bind(sdk.users),
    },
    organizations: {
      createOrganization: sdk.organizations.createOrganization.bind(
        sdk.organizations,
      ),
      getOrganization: bindClerkRead(
        sdk.organizations.getOrganization.bind(sdk.organizations),
      ),
      getOrganizationMembershipList: bindClerkRead(
        sdk.organizations.getOrganizationMembershipList.bind(sdk.organizations),
      ),
      getOrganizationInvitationList: bindClerkRead(
        sdk.organizations.getOrganizationInvitationList.bind(sdk.organizations),
      ),
      createOrganizationInvitation:
        sdk.organizations.createOrganizationInvitation.bind(sdk.organizations),
      revokeOrganizationInvitation:
        sdk.organizations.revokeOrganizationInvitation.bind(sdk.organizations),
      updateOrganizationMembership:
        sdk.organizations.updateOrganizationMembership.bind(sdk.organizations),
      deleteOrganizationMembership:
        sdk.organizations.deleteOrganizationMembership.bind(sdk.organizations),
      updateOrganization: sdk.organizations.updateOrganization.bind(
        sdk.organizations,
      ),
      updateOrganizationLogo: sdk.organizations.updateOrganizationLogo.bind(
        sdk.organizations,
      ),
      deleteOrganization: sdk.organizations.deleteOrganization.bind(
        sdk.organizations,
      ),
    },
    blocklistIdentifiers: {
      getBlocklistIdentifierList: bindClerkRead(
        sdk.blocklistIdentifiers.getBlocklistIdentifierList.bind(
          sdk.blocklistIdentifiers,
        ),
      ),
    },
  };
});

export const clerk$: Computed<ClerkClient> = computed((): ClerkClient => {
  return clerkClient();
});

// Clerk 3.13.1 throws bare SyntaxErrors from JSON and base64url decoding
// during cookie selection. Only recognize that path, since a provider response
// can also fail to parse. Bundling can rename decodeJwt to decodeJwt$1.
function isMalformedSessionCookie(error: unknown): error is SyntaxError {
  return (
    error instanceof SyntaxError &&
    error.stack?.includes(".usesSuffixedCookies (") === true &&
    /\bat decodeJwt(?:\$\d+)? \(/u.test(error.stack)
  );
}

/**
 * Clerk's `RequestState` is a wide union whose members disagree about what
 * `toAuth()` returns, so it is collapsed here rather than mirrored: callers
 * keep only the signed-in identity and a bounded expiry signal.
 */
export async function authenticateClerkSession(
  request: Request,
  options?: { readonly authorizedParties: readonly string[] },
): Promise<ClerkSessionAuthentication> {
  const result = await settle(
    clerkSdk().authenticateRequest(request, {
      acceptsToken: "session_token",
      ...(options ? { authorizedParties: [...options.authorizedParties] } : {}),
    }),
  );
  if (!result.ok) {
    if (!isMalformedSessionCookie(result.error)) {
      throw result.error;
    }
    // The exception message and stack can contain decoded credential data.
    L.warn("Rejected malformed Clerk session cookie", {
      phase: "session_cookie_decode",
      error_class: result.error.name,
    });
    return { identity: null };
  }

  const requestState = result.value;
  if (!requestState.isAuthenticated) {
    // Clerk appends the refresh outcome to expired session errors. Never
    // forward the provider's message, token, or variable reason to the App.
    const reason = requestState.reason;
    return {
      identity: null,
      tokenExpired:
        reason === "token-expired" ||
        reason === "session-token-expired" ||
        reason?.startsWith("session-token-expired-refresh-") === true,
    };
  }

  const auth = requestState.toAuth();
  const party = auth.sessionClaims?.azp;
  if (typeof party === "string") {
    const origin = url().safeParse(party);
    if (!origin.success) {
      return { identity: null };
    }
    const hostname = new URL(origin.data).hostname.replace(/\.$/u, "");
    // User-hosted origins are never general App clients, including credentials
    // issued before the satellite was removed. Site delivery uses its own handles.
    if (
      [env("OKOU_PUBLIC_HOST_DOMAIN"), env("ZERO_HOST_DOMAIN")].some(
        (domain) => {
          const normalized = domain.toLowerCase().replace(/\.$/u, "");
          return hostname === normalized || hostname.endsWith(`.${normalized}`);
        },
      )
    ) {
      return { identity: null };
    }
  }
  const userId: unknown = auth.userId;
  if (typeof userId !== "string" || userId.length === 0) {
    return { identity: null };
  }

  return {
    identity: {
      recentlyVerified: auth.has?.({ reverification: "moderate" }) === true,
      userId,
      sessionId:
        typeof auth.sessionId === "string" && auth.sessionId.length > 0
          ? auth.sessionId
          : null,
      orgId: auth.orgId ?? null,
      orgRole: auth.orgRole ?? null,
    },
  };
}

export async function verifyClerkWebhook(
  request: Request,
  options: { readonly signingSecret?: string },
): Promise<ClerkWebhookEvent> {
  return await verifyWebhook(request, options);
}
