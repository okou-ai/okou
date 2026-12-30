import { authorizationRunId$ } from "../services/connector-native-return";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { REMOTE_AGENT_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/remote-devices";
import { command, computed, state, type Computed } from "ccstate";
import { isStaffOrg } from "@okouai/core/staff-org";
import { SESSION_TOKEN_EXPIRED_HEADER } from "@okouai/api-contracts/contracts/client-headers";

import { providerUnavailable, resourceUnavailable } from "../../lib/error";
import { logger } from "../../lib/log";
import {
  clerkRateLimit,
  clerkReadUnavailable,
  clerk$,
  isClerkResourceNotFound,
  ClerkOAuthVerificationUnavailableError,
  isClerkOAuthAccessToken,
  verifyClerkOAuthAccessToken,
  type ClerkOAuthIdentity,
} from "../external/clerk";
import { bestEffort, joinAll, settle } from "../utils";
import {
  isPatToken,
  isSandboxToken,
  verifyCliToken,
  verifySandboxToken,
  verifyOkouToken,
  verifyRemoteAgentToken,
} from "./tokens";
import { clerkSessionAuth$, clerkSessionTokenExpired$ } from "./clerk-session";
import {
  clerkMcpEnabled,
  DEBUG_MCP_RESOURCE,
  mcpServerConfig,
} from "../../lib/mcp-server-config";
import type { Capability } from "@okouai/api-contracts/contracts/capabilities";
import { RunAgentAuthContext, AuthContext, CliAuth } from "../../types/auth";
import {
  cliTokenRecord,
  getMemberRoleAndUpdateCache$,
  updateCliTokenLastUsedAt$,
} from "../services/auth.service";
import {
  authorization$,
  cookie$,
  clerkMcpGrant$,
  mcpToolAuth$,
  route$,
  setResHeader$,
} from "../context/hono";

const L = logger("AuthContext");

export interface AuthOptions {
  /** Explicitly admit the Admin MCP audience on member operations only. */
  readonly orgAdminOAuth?: "read" | "write";
  /** Only the self-identity probe may admit a Debug MCP grant. */
  readonly debugMcpOAuth?: true;
  /** Accept an organization OAuth grant only for this operation's scope. */
  readonly oauthScope?: string | readonly string[];
  /** Opt into verified OKOU_TOKEN access, optionally requiring a conditional grant. */
  readonly agentAccess?: true | Capability;
  /** Only the device directory, approval and device tunnel routes opt in. */
  readonly remoteAgent?: true;
  /** Admit both Run and sandbox credentials, subject to the route's credential type filter. */
  readonly acceptAnySandboxCapability?: boolean;
  readonly requireOrganization?: boolean;
  readonly missingOrganizationStatus?: 400 | 401;
}

export type AuthErrorResponse = {
  readonly status: 400 | 401 | 403 | 503;
  readonly body: {
    readonly error: { readonly message: string; readonly code: string };
  };
};

type OrganizationAuthContext = AuthContext & { readonly orgId: string };

/** Delegated Admin and Debug checks must observe removals on the next read. */
async function readLiveOAuthContext(
  client: ReturnType<typeof clerk$.read>,
  principal: ClerkOAuthIdentity,
  signal: AbortSignal,
): Promise<AuthContext | null> {
  const read = await settle(
    client.organizations.getOrganizationMembershipList(
      {
        organizationId: principal.orgId,
        userId: [principal.userId],
        limit: 1,
      },
      undefined,
      signal,
    ),
    signal,
  );
  if (!read.ok) {
    if (isClerkResourceNotFound(read.error)) {
      return null;
    }
    throw read.error;
  }
  const member = read.value.data.find((candidate) => {
    return (
      candidate.organization.id === principal.orgId &&
      candidate.publicUserData?.userId === principal.userId
    );
  });
  if (!member) {
    return null;
  }
  return {
    tokenType: "oauth",
    ...principal,
    orgRole: member.role === "org:admin" ? "admin" : "member",
  };
}

function oauthAccessAllowed(
  auth: Extract<AuthContext, { tokenType: "oauth" }>,
  options: AuthOptions,
): boolean {
  if (options.orgAdminOAuth) {
    return (
      auth.orgRole === "admin" &&
      auth.scopes.includes("okou:admin:read") &&
      (options.orgAdminOAuth !== "write" ||
        auth.scopes.includes("okou:admin:write"))
    );
  }
  const requiredScope = options.oauthScope;
  return typeof requiredScope === "string"
    ? auth.scopes.includes(requiredScope)
    : (requiredScope?.some((scope) => {
        return auth.scopes.includes(scope);
      }) ?? false);
}

const innerAuthContext$ = state<AuthContext | null>(null);

export const authContext$: Computed<AuthContext> = computed((get) => {
  const ctx = get(innerAuthContext$);
  if (ctx === null) {
    throw new Error("authContext$ accessed outside an authRoute scope");
  }
  return ctx;
});

export const organizationAuthContext$: Computed<OrganizationAuthContext> =
  computed((get): OrganizationAuthContext => {
    const ctx = get(authContext$);
    if (!ctx.orgId) {
      throw new Error(
        "organizationAuthContext$ accessed without requireOrganization auth",
      );
    }
    return { ...ctx, orgId: ctx.orgId };
  });

export const setAuthContext$ = command(({ set }, ctx: AuthContext): void => {
  set(innerAuthContext$, ctx);
  set(authorizationRunId$, ctx.tokenType === "agent" ? ctx.runId : undefined);
});

const cliAuth$ = command(
  async (
    { get, set },
    cliAuth: CliAuth,
    signal: AbortSignal,
  ): Promise<AuthContext | null> => {
    const resolved = await get(cliTokenRecord(cliAuth));
    signal.throwIfAborted();
    if (!resolved) {
      return null;
    }

    const [membership] = await joinAll([
      set(
        getMemberRoleAndUpdateCache$,
        resolved.orgId,
        resolved.userId,
        signal,
      ),
      bestEffort(
        set(updateCliTokenLastUsedAt$, cliAuth.tokenId, signal),
        signal,
      ),
    ]);
    signal.throwIfAborted();
    // A deleted Clerk identity must not degrade into the user-only context a
    // non-member legitimately receives; returning null reaches the existing
    // 401 result instead.
    if (membership.kind === "identity_not_found") {
      return null;
    }
    if (membership.kind === "not_member") {
      return {
        tokenType: "pat",
        userId: resolved.userId,
      };
    }

    return {
      tokenType: "pat",
      userId: resolved.userId,
      orgId: resolved.orgId,
      orgRole: membership.role,
    };
  },
);

function resolveSandboxAuth(token: string): AuthContext | null {
  const sandboxAuth = verifySandboxToken(token);
  if (!sandboxAuth) {
    return null;
  }

  return {
    tokenType: "sandbox",
    userId: sandboxAuth.userId,
    orgId: sandboxAuth.orgId,
    runId: sandboxAuth.runId,
    ...(sandboxAuth.threadId ? { chatThreadId: sandboxAuth.threadId } : {}),
  };
}

const agentAuth$ = command(
  async (
    { set },
    token: string,
    options: AuthOptions,
    signal: AbortSignal,
  ): Promise<AuthContext | null> => {
    const agentAuth = verifyOkouToken(token);
    if (!agentAuth) {
      return null;
    }

    const access = options.agentAccess;
    if (!access && !options.acceptAnySandboxCapability) {
      return null;
    }
    if (
      typeof access === "string" &&
      !agentAuth.capabilities.includes(access)
    ) {
      return null;
    }

    const result: RunAgentAuthContext = {
      tokenType: "agent",
      userId: agentAuth.userId,
      orgId: agentAuth.orgId,
      runId: agentAuth.runId,
      ...(agentAuth.chatThreadId
        ? { chatThreadId: agentAuth.chatThreadId }
        : {}),
      browserSessionId: agentAuth.browserSessionId,
      ...(agentAuth.nodeAssignment
        ? { nodeAssignment: agentAuth.nodeAssignment }
        : {}),
      capabilities: [...agentAuth.capabilities],
    };

    const membership = await set(
      getMemberRoleAndUpdateCache$,
      agentAuth.orgId,
      agentAuth.userId,
      signal,
    );
    if (membership.kind === "identity_not_found") {
      return null;
    }
    if (membership.kind === "not_member") {
      return {
        tokenType: "agent" as const,
        userId: result.userId,
        runId: result.runId,
      };
    }

    return { ...result, orgRole: membership.role };
  },
);

const sandboxTokenAuth$ = command(
  async (
    { set },
    token: string,
    options: AuthOptions,
    signal: AbortSignal,
  ): Promise<AuthContext | null> => {
    const agentResult = await set(agentAuth$, token, options, signal);
    if (agentResult) {
      return agentResult;
    }

    return options.acceptAnySandboxCapability
      ? resolveSandboxAuth(token)
      : null;
  },
);

async function legacyDebugGrant(authorization: string | undefined) {
  const bearer = authorization?.match(/^Bearer +([^\s,]+)$/iu)?.[1];
  if (!bearer || !isClerkOAuthAccessToken(bearer)) {
    return undefined;
  }
  return await verifyClerkOAuthAccessToken(bearer, {
    resource: DEBUG_MCP_RESOURCE,
    requireResourceBinding: true,
  });
}

const debugMcpAuth$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<AuthContext | AuthErrorResponse | null> => {
    set(setResHeader$, "Cache-Control", "no-store");
    const principal = clerkMcpEnabled()
      ? get(clerkMcpGrant$)?.principal
      : await legacyDebugGrant(get(authorization$));
    signal.throwIfAborted();
    if (!principal || !isStaffOrg(principal.orgId)) {
      return null;
    }
    // A grant without read access must not depend on Clerk membership availability.
    if (!principal.scopes.includes("okou:debug:read")) {
      return resourceUnavailable("Insufficient scope");
    }
    return await readLiveOAuthContext(get(clerk$), principal, signal);
  },
);

const remoteAgentAuth$ = command(
  async (
    { set },
    token: string,
    options: AuthOptions,
    signal: AbortSignal,
  ): Promise<AuthContext | null> => {
    if (!options.remoteAgent || !options.agentAccess) {
      return null;
    }
    const remote = verifyRemoteAgentToken(token);
    if (remote) {
      if (
        typeof options.agentAccess === "string" &&
        !remote.capabilities.includes(options.agentAccess)
      ) {
        return null;
      }
      const membership = await set(
        getMemberRoleAndUpdateCache$,
        remote.orgId,
        remote.userId,
        signal,
      );
      signal.throwIfAborted();
      if (membership.kind !== "member") {
        return null;
      }
      const flags = await set(
        loadUserFeatureSwitchContext$,
        remote.orgId,
        remote.userId,
        signal,
      );
      signal.throwIfAborted();
      if (!isFeatureEnabled(FeatureSwitchKey.RemoteAgentSessions, flags)) {
        return null;
      }
      return {
        tokenType: "remote-agent",
        userId: remote.userId,
        orgId: remote.orgId,
        orgRole: membership.role,
        capabilities: remote.capabilities,
        browserSessionId: remote.browserSessionId,
        expiresAt: remote.exp,
      };
    }
    return null;
  },
);

const resolvedAuthContext$ = command(
  async (
    { get, set },
    options: AuthOptions,
    signal: AbortSignal,
  ): Promise<AuthContext | null> => {
    const authHeader = get(authorization$);
    if (!authHeader?.startsWith("Bearer ")) {
      if (!get(cookie$)) {
        return null;
      }
      return await get(clerkSessionAuth$);
    }

    const token = authHeader.substring(7);

    if (isPatToken(token)) {
      const cliAuth = verifyCliToken(token);
      if (cliAuth) {
        const result = await set(cliAuth$, cliAuth, signal);
        if (result) {
          return result;
        }
      }
      return null;
    }

    if (token.startsWith(REMOTE_AGENT_TOKEN_PREFIX)) {
      return set(remoteAgentAuth$, token, options, signal);
    }

    if (isSandboxToken(token)) {
      return await set(sandboxTokenAuth$, token, options, signal);
    }

    if (isClerkOAuthAccessToken(token)) {
      if (!options.oauthScope && !options.orgAdminOAuth) {
        return null;
      }
      const config = options.orgAdminOAuth
        ? { resource: "https://admin.okou.ai/mcp" }
        : mcpServerConfig();
      const principal = config
        ? await verifyClerkOAuthAccessToken(token, config)
        : null;
      signal.throwIfAborted();
      if (principal) {
        if (options.orgAdminOAuth) {
          return await readLiveOAuthContext(get(clerk$), principal, signal);
        }
        const membership = await set(
          getMemberRoleAndUpdateCache$,
          principal.orgId,
          principal.userId,
          signal,
        );
        if (membership.kind !== "member") {
          return null;
        }
        return { tokenType: "oauth", ...principal, orgRole: membership.role };
      }
      // Expired or invalid OAuth must never fall through to a different
      // identity supplied by a browser session/cookie.
      return null;
    }

    const session = await get(clerkSessionAuth$);
    signal.throwIfAborted();
    if (!session && token && (await get(clerkSessionTokenExpired$))) {
      signal.throwIfAborted();
      set(setResHeader$, SESSION_TOKEN_EXPIRED_HEADER, "1");
      set(setResHeader$, "Cache-Control", "no-store");
    }
    return session;
  },
);

function missingCapabilityError(capability: Capability): AuthErrorResponse {
  const message =
    capability === "computer-use:write"
      ? "Computer Use is not authorized for this run. Authorize a computer once in the conversation, then retry."
      : `Missing required capability: ${capability}`;
  return {
    status: 403,
    body: {
      error: {
        message,
        code: "FORBIDDEN",
      },
    },
  };
}

function missingOrganizationError(status: 400 | 401): AuthErrorResponse {
  if (status === 401) {
    return {
      status: 401,
      body: {
        error: { message: "Not authenticated", code: "UNAUTHORIZED" },
      },
    };
  }

  return {
    status: 400,
    body: {
      error: {
        message: "Explicit org context required — ensure active org in session",
        code: "BAD_REQUEST",
      },
    },
  };
}

function sandboxTokenAuthError(
  token: string,
  options: AuthOptions,
): AuthErrorResponse | null {
  if (!isSandboxToken(token)) {
    return null;
  }

  const sandboxAuth = verifySandboxToken(token);
  const agentAuth = sandboxAuth ? null : verifyOkouToken(token);
  if (!sandboxAuth && !agentAuth) {
    return null;
  }

  if (typeof options.agentAccess === "string") {
    return missingCapabilityError(options.agentAccess);
  }

  return {
    status: 403,
    body: {
      error: {
        message: "This endpoint is not available for sandbox tokens",
        code: "FORBIDDEN",
      },
    },
  };
}

const requestAuth$ = command(
  async ({ get, set }, options: AuthOptions, signal: AbortSignal) => {
    if (options.debugMcpOAuth) {
      return await set(debugMcpAuth$, signal);
    }
    // Only the internal MCP tool app can supply this identity. Leave scope
    // checks to oauthAccessAllowed, just as for a verified HTTP grant.
    const toolAuth = get(mcpToolAuth$);
    if (toolAuth) {
      return options.oauthScope && !options.orgAdminOAuth ? toolAuth : null;
    }
    return await set(resolvedAuthContext$, options, signal);
  },
);

export const requiredAuthContext$ = command(
  async (
    { get, set },
    options: AuthOptions,
    signal: AbortSignal,
  ): Promise<AuthContext | AuthErrorResponse> => {
    const authHeader = get(authorization$);
    const resolved = await settle(set(requestAuth$, options, signal), signal);
    if (!resolved.ok) {
      if (resolved.error instanceof ClerkOAuthVerificationUnavailableError) {
        set(setResHeader$, "Cache-Control", "no-store");
        return providerUnavailable(
          "OAuth verification is temporarily unavailable",
        );
      }
      // The Debug Worker needs to distinguish throttling from a revoked grant.
      if (options.debugMcpOAuth) {
        const limit = clerkRateLimit(resolved.error);
        if (limit) {
          set(setResHeader$, "Retry-After", String(limit.retryAfterSeconds));
          return providerUnavailable("Membership verification is rate limited");
        }
      }
      const unavailable = clerkReadUnavailable(resolved.error);
      if (!unavailable) {
        throw resolved.error;
      }

      // An exhausted provider retry stays an actionable error-level record.
      const route = get(route$);
      L.error("Clerk read unavailable during authentication", {
        type: "provider_unavailable",
        provider: "clerk",
        provider_status: unavailable.providerStatus,
        failure_class: unavailable.failureClass,
        method: route.method,
        route: route.path,
      });
      set(setResHeader$, "Cache-Control", "no-store");
      return providerUnavailable(
        "Authentication provider is temporarily unavailable",
      );
    }

    const authContext = resolved.value;
    if (authContext) {
      if ("status" in authContext) {
        return authContext;
      }
      if (
        authContext.tokenType === "oauth" &&
        !options.debugMcpOAuth &&
        !oauthAccessAllowed(authContext, options)
      ) {
        return resourceUnavailable(
          options.orgAdminOAuth
            ? "Admin access required"
            : "Insufficient scope",
        );
      }
      if (options.requireOrganization && !authContext.orgId) {
        return missingOrganizationError(
          options.missingOrganizationStatus ?? 400,
        );
      }
      return authContext;
    }

    if (authHeader?.startsWith("Bearer ")) {
      const error = sandboxTokenAuthError(authHeader.substring(7), options);
      if (error) {
        return error;
      }
    }

    return {
      status: 401 as const,
      body: {
        error: { message: "Not authenticated", code: "UNAUTHORIZED" },
      },
    };
  },
);
