import { nodeMemberVersions$ } from "../services/node-access-versions";
import {
  type IrohHostTransport,
  NODE_V3_PRESENCE,
  NODE_TUNNEL_V3_CAPABILITY,
  NODE_AGENT_CATALOG,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  REMOTE_SHARE_CAPABILITY,
  REMOTE_UPDATE_CAPABILITY,
} from "@okouai/api-contracts/contracts/remote-devices";
import { androidUpgradeRequired } from "../../lib/android-client-compatibility";
import { desktopUpgradeRequired } from "../../lib/desktop-compatibility";
import {
  command,
  type Command,
  type Computed,
  type Getter,
  type Setter,
} from "ccstate";
import {
  computerUseSessionHostsContract as contract,
  deviceNodeContract,
} from "@okouai/api-contracts/contracts/computer-use";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { computerUseHostChannelName } from "@okouai/api-contracts/contracts/realtime";

import { httpError, notFound, providerUnavailable } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import {
  organizationAuthContext$,
  requiredAuthContext$,
  setAuthContext$,
} from "../auth/auth-context";
import {
  type BodyResult,
  bodyResultOf,
  pathParamsOf,
} from "../context/request";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { catalogAdmission } from "../../lib/agent-catalog-relay";
import { authorization$, request$, setResHeader$ } from "../context/hono";
import { clerkRateLimit, clerkReadUnavailable } from "../external/clerk";
import {
  createComputerUseHostRealtimeToken$,
  publishRequiredComputerUpdateSafely$,
} from "../external/realtime";
import {
  isNodeHostCredential,
  resolveComputerUseHost$,
  resolveNodeHostByCredential$,
  type ComputerUseSessionIdentity,
  type NodeHostIdentity,
} from "../services/computer-use-host-auth.service";
import { settle } from "../utils";
import type { RouteEntry } from "../route-entry";
import {
  requiredHostUpgrade,
  enrollNodeComputerUseHost$,
  startComputerUseHost$,
  startNodeComputerUseHost$,
  revokeNodeComputerUseHost$,
  syncComputerUseHostState$,
  stopComputerUseHost$,
} from "../services/computer-use.service";
import { resolveIrohRelaySession$ } from "../services/iroh-transport";
import {
  listHostWorkspaceTargets$,
  syncOwnedSkills$,
} from "../services/workspace.service";

// Clerk registers this scope for the installed device-flow client.
const NODE_HOST_OAUTH_SCOPE = "okou:gateway:host";

function computerLimitReached(limit: number) {
  return httpError(
    403,
    "COMPUTER_LIMIT_REACHED",
    `You can connect up to ${limit} ${limit === 1 ? "computer" : "computers"} in this workspace. Remove a computer before connecting another.`,
  );
}

const invalidSession = Object.freeze({
  status: 401 as const,
  body: {
    error: {
      code: "UNAUTHORIZED",
      message: "A valid Clerk session or node credential is required",
    },
  },
});
const forbiddenHost = Object.freeze({
  status: 403 as const,
  body: {
    error: {
      code: "FORBIDDEN",
      message: "Node credential is not authorized for this host",
    },
  },
});
const invalidHostProfile = httpError(
  403,
  "INVALID_HOST_PROFILE",
  "This host profile is not allowed for this installation or session",
);
const invalidIrohTransport = Object.freeze({
  status: 403 as const,
  body: {
    error: {
      code: "INVALID_IROH_TRANSPORT",
      message: "Invalid iroh endpoint proof or relay URL",
    },
  },
});
const invalidConnection = Object.freeze(
  createErrorResponse(
    "HOST_CONNECTION_INVALID",
    "Computer-use host connection is no longer authorized",
  ),
);

type HostRouteAuth =
  | {
      readonly kind: "session";
      readonly identity: ComputerUseSessionIdentity;
    }
  | {
      readonly kind: "node";
      readonly identity: NodeHostIdentity;
    };

function extractBearerToken(header: string | undefined): string | null {
  if (!header?.startsWith("Bearer ")) {
    return null;
  }
  const token = header.substring(7).trim();
  return token.length > 0 ? token : null;
}

const resolveHostRouteAuth$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<
    | { readonly ok: true; readonly auth: HostRouteAuth }
    | {
        readonly ok: false;
        readonly response:
          | typeof invalidSession
          | {
              readonly status: 400 | 401 | 403 | 503;
              readonly body: {
                readonly error: {
                  readonly message: string;
                  readonly code: string;
                };
              };
            };
      }
  > => {
    const bearer = extractBearerToken(get(authorization$));
    if (bearer && isNodeHostCredential(bearer)) {
      const node = await set(resolveNodeHostByCredential$, bearer, signal);
      signal.throwIfAborted();
      if (!node) {
        return { ok: false, response: invalidSession };
      }
      return {
        ok: true,
        auth: { kind: "node", identity: node },
      };
    }

    const result = await set(
      requiredAuthContext$,
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      signal,
    );
    signal.throwIfAborted();
    if ("status" in result) {
      return { ok: false, response: result };
    }
    if (result.tokenType !== "session") {
      return {
        ok: false,
        response: {
          status: 403 as const,
          body: {
            error: {
              message:
                "This endpoint does not accept the provided credential type",
              code: "FORBIDDEN",
            },
          },
        },
      };
    }
    if (!result.sessionId || !result.orgId) {
      return { ok: false, response: invalidSession };
    }
    set(setAuthContext$, result);
    return {
      ok: true,
      auth: {
        kind: "session",
        identity: {
          userId: result.userId,
          orgId: result.orgId,
          sessionId: result.sessionId,
        },
      },
    };
  },
);

const mapClerkRouteError$ = command(({ set }, error: unknown) => {
  const rateLimit = clerkRateLimit(error);
  if (rateLimit) {
    set(setResHeader$, "Retry-After", String(rateLimit.retryAfterSeconds));
    return {
      status: 429 as const,
      body: {
        error: {
          code: "TOO_MANY_REQUESTS" as const,
          message: "Authentication provider is rate limited",
        },
      },
    };
  }
  if (clerkReadUnavailable(error)) {
    return providerUnavailable(
      "Authentication provider is temporarily unavailable",
    );
  }
  return null;
});

function withClerkErrorMapping<T>(
  handler$: Command<Promise<T>, [AbortSignal]>,
) {
  return command(async ({ set }, signal: AbortSignal) => {
    const result = await settle(set(handler$, signal), signal);
    if (result.ok) {
      return result.value;
    }
    const mapped = set(mapClerkRouteError$, result.error);
    if (mapped) {
      return mapped;
    }
    throw result.error;
  });
}

function hostRoute<T>(
  handler$: Command<Promise<T>, [HostRouteAuth, AbortSignal]>,
) {
  return withClerkErrorMapping(
    command(async ({ set }, signal: AbortSignal) => {
      const authResult = await set(resolveHostRouteAuth$, signal);
      if (!authResult.ok) {
        return authResult.response;
      }
      return await set(handler$, authResult.auth, signal);
    }),
  );
}

function enrollRoute<T>(handler$: Command<Promise<T>, [AbortSignal]>) {
  return authRoute(
    {
      requireOrganization: true,
      missingOrganizationStatus: 401,
      accept: ["oauth"],
      oauthScope: NODE_HOST_OAUTH_SCOPE,
    },
    withClerkErrorMapping(handler$),
  );
}

function nodeHostMismatch(auth: HostRouteAuth, hostId: string): boolean {
  return auth.kind === "node" && auth.identity.boundHostId !== hostId;
}

function hostBodyHandler<
  TParams extends { readonly hostId: string },
  TBody,
  TError,
  TResult,
>(
  params$: Computed<TParams>,
  body$: Computed<
    Promise<
      | { readonly ok: true; readonly data: TBody }
      | { readonly ok: false; readonly response: TError }
    >
  >,
  run: (
    ctx: { readonly get: Getter; readonly set: Setter },
    input: {
      readonly auth: HostRouteAuth;
      readonly params: TParams;
      readonly body: TBody;
    },
    signal: AbortSignal,
  ) => Promise<TResult>,
) {
  return command(async (ctx, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = ctx.get(params$);
    if (nodeHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const body = await ctx.get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    return await run(ctx, { auth, params, body: body.data }, signal);
  });
}

// Installed clients put the host ID in the path. The shared v3 routes
// carry it in the validated body, with exactly the same authority checks.
function generationHandlers<TBody, TResult>(
  params$: Computed<{ hostId: string }>,
  body$: Computed<Promise<BodyResult<TBody>>>,
  v3Body$: Computed<Promise<BodyResult<TBody & { hostId: string }>>>,
  run: (
    ctx: { readonly get: Getter; readonly set: Setter },
    input: { auth: HostRouteAuth; body: TBody & { hostId: string } },
    signal: AbortSignal,
  ) => Promise<TResult>,
) {
  return {
    installed: hostRoute(
      hostBodyHandler(params$, body$, (ctx, { auth, params, body }, signal) => {
        return run(
          ctx,
          { auth, body: { ...body, hostId: params.hostId } },
          signal,
        );
      }),
    ),
    v3: hostRoute(
      command(async (ctx, auth: HostRouteAuth, signal: AbortSignal) => {
        const body = await ctx.get(v3Body$);
        signal.throwIfAborted();
        if (!body.ok) {
          return body.response;
        }
        const { hostId } = body.data;
        if (nodeHostMismatch(auth, hostId)) {
          return forbiddenHost;
        }
        return run(ctx, { auth, body: body.data }, signal);
      }),
    ),
  };
}

const enrollBody$ = bodyResultOf(contract.enroll);
const enroll$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "oauth") {
    return invalidSession;
  }
  const body = await get(enrollBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const result = await set(
    enrollNodeComputerUseHost$,
    {
      ...body.data,
      hostKind: body.data.hostKind ?? "standalone",
      userId: auth.userId,
      orgId: auth.orgId,
    },
    signal,
  );
  if (result.status === "invalid_host_profile") {
    return invalidHostProfile;
  }
  if (result.status === "computer_limit_reached") {
    return computerLimitReached(result.limit);
  }
  if (result.status === "upgrade_required") {
    return desktopUpgradeRequired(result.minimumSupportedVersion);
  }
  if (result.status === "invalid_session") {
    return invalidSession;
  }
  set(setResHeader$, "Cache-Control", "no-store");
  return {
    status: 200 as const,
    body: {
      hostId: result.hostId,
      hostCredential: result.hostCredential,
    },
  };
});

const hostRelay$ = command(
  async (
    { set },
    { identity }: HostRouteAuth,
    host: {
      readonly supportedCapabilities: readonly string[];
      readonly irohTransport?: IrohHostTransport | null | undefined;
    },
    signal: AbortSignal,
  ) => {
    if (
      !host.irohTransport &&
      !host.supportedCapabilities.includes(NODE_TUNNEL_V3_CAPABILITY)
    ) {
      return {};
    }
    const relay = await set(
      resolveIrohRelaySession$,
      { userId: identity.userId, orgId: identity.orgId },
      signal,
    );
    signal.throwIfAborted();
    if (!relay) {
      return {};
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    return {
      irohRelays: [...relay.relayUrls],
      irohRelayToken: relay.relayToken,
    };
  },
);

// The v3 entry point already enforces its strict, disjoint device and Run
// schemas. Installed clients may include extra fields on registration.
const registerBody$ = bodyResultOf(contract.register);
const register$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const body = await get(registerBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const registration = body.data;
    const result =
      auth.kind === "node"
        ? await set(
            startNodeComputerUseHost$,
            {
              ...registration,
              hostKind: registration.hostKind ?? "standalone",
              hostId: auth.identity.boundHostId,
              userId: auth.identity.userId,
              orgId: auth.identity.orgId,
              credentialHash: auth.identity.credentialHash,
            },
            signal,
          )
        : await set(
            startComputerUseHost$,
            {
              ...registration,
              hostKind: registration.hostKind ?? "desktop",
              ...auth.identity,
            },
            signal,
          );
    if (result.status === "computer_limit_reached") {
      return computerLimitReached(result.limit);
    }
    if (result.status === "invalid_host_profile") {
      return invalidHostProfile;
    }
    if (result.status === "android_upgrade_required") {
      set(setResHeader$, "Cache-Control", "no-store");
      return {
        status: 426 as const,
        body: androidUpgradeRequired(result.minimumSupportedVersion),
      };
    }
    if (result.status === "upgrade_required") {
      return desktopUpgradeRequired(result.minimumSupportedVersion);
    }
    if (result.status === "invalid_session") {
      return invalidSession;
    }
    if (result.status === "invalid_iroh_transport") {
      return invalidIrohTransport;
    }
    const relay = await set(hostRelay$, auth, registration, signal);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        hostId: result.hostId,
        connectionGeneration: result.connectionGeneration,
        rendezvous: false as const,
        v3Channel: computerUseHostChannelName(
          auth.identity.userId,
          auth.identity.orgId,
          result.hostId,
          result.connectionGeneration,
        ),
        ...relay,
      },
    };
  },
);

const stateHandlers = generationHandlers(
  pathParamsOf(contract.state),
  bodyResultOf(contract.state),
  bodyResultOf(deviceNodeContract.state),
  async ({ set }, { auth, body }, signal) => {
    const result = await set(
      syncComputerUseHostState$,
      {
        ...body,
        hostKind:
          body.hostKind ?? (auth.kind === "node" ? "standalone" : "desktop"),
        ...auth.identity,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_host_profile") {
      return invalidHostProfile;
    }
    if (result.status === "android_upgrade_required") {
      set(setResHeader$, "Cache-Control", "no-store");
      return {
        status: 426 as const,
        body: androidUpgradeRequired(result.minimumSupportedVersion),
      };
    }
    if (result.status === "upgrade_required") {
      return desktopUpgradeRequired(result.minimumSupportedVersion);
    }
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    if (result.status === "invalid_iroh_transport") {
      return invalidIrohTransport;
    }
    const relay = await set(hostRelay$, auth, body, signal);
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        ok: true as const,
        hostId: result.hostId,
        ...relay,
      },
    };
  },
);

const v3Access$ = hostBodyHandler(
  pathParamsOf(contract.v3Access),
  bodyResultOf(contract.v3Access),
  async ({ get, set }, { auth, params, body }, signal) => {
    const host = await set(
      resolveComputerUseHost$,
      { ...auth.identity, ...params, ...body },
      signal,
    );
    const catalog = currentRequestRuntime()?.storage.AGENT_CATALOG;
    if (!host?.supportedCapabilities.includes(NODE_V3_PRESENCE)) {
      return invalidConnection;
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    return {
      status: 200 as const,
      body: {
        ...(body.catalog &&
        catalog &&
        host.supportedCapabilities.includes(NODE_AGENT_CATALOG)
          ? {
              catalog: await catalogAdmission(
                catalog,
                auth.identity,
                get(request$).url,
                {
                  role: "host",
                  id: host.id,
                  generation: host.connectionGeneration,
                },
              ),
            }
          : {}),
        control: host.controlRevocation,
        network: host.networkRevocation,
        generation: host.connectionGeneration,
        ...(host.supportedCapabilities.includes(REMOTE_SHARE_CAPABILITY)
          ? { members: await set(nodeMemberVersions$, host.id, signal) }
          : {}),
      },
    };
  },
);
const realtimeTokenHandlers = generationHandlers(
  pathParamsOf(contract.realtimeToken),
  bodyResultOf(contract.realtimeToken),
  bodyResultOf(deviceNodeContract.realtimeToken),
  async ({ set }, { auth, body }, signal) => {
    const authority = { ...body, ...auth.identity };
    const host = await set(resolveComputerUseHost$, authority, signal);
    if (!host) {
      return invalidConnection;
    }
    const token = await set(
      createComputerUseHostRealtimeToken$,
      authority,
      signal,
    );
    // An idle host can renew its presence indefinitely without a state change.
    // Keep its subscription alive to deliver the update on this generation.
    if (
      host.supportedCapabilities.includes(REMOTE_UPDATE_CAPABILITY) &&
      requiredHostUpgrade(host)
    ) {
      set(publishRequiredComputerUpdateSafely$, authority);
    }
    return { status: 200 as const, body: token };
  },
);

const unregisterHandlers = generationHandlers(
  pathParamsOf(contract.stop),
  bodyResultOf(contract.stop),
  bodyResultOf(deviceNodeContract.unregister),
  async ({ set }, { auth, body }, signal) => {
    const result = await set(
      stopComputerUseHost$,
      { ...body, ...auth.identity },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return {
      status: 200 as const,
      body: { ok: true as const, hostId: result.hostId },
    };
  },
);

const revoke$ = hostBodyHandler(
  pathParamsOf(contract.revoke),
  bodyResultOf(contract.revoke),
  async ({ set }, { auth, params }, signal) => {
    const result = await set(
      revokeNodeComputerUseHost$,
      {
        hostId: params.hostId,
        orgId: auth.identity.orgId,
        userId: auth.identity.userId,
        ...(auth.kind === "node"
          ? { credentialHash: auth.identity.credentialHash }
          : { sessionId: auth.identity.sessionId }),
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return {
      status: 200 as const,
      body: { ok: true as const, hostId: result.hostId },
    };
  },
);

const workspacesParams$ = pathParamsOf(contract.workspaces);
const hostWorkspaces$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const params = get(workspacesParams$);
    if (nodeHostMismatch(auth, params.hostId)) {
      return forbiddenHost;
    }
    const result = await set(
      listHostWorkspaceTargets$,
      {
        hostId: params.hostId,
        orgId: auth.identity.orgId,
        userId: auth.identity.userId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "not_found") {
      return notFound("Computer-use host not found");
    }
    return {
      status: 200 as const,
      body: {
        personalSkillsHash: result.personalSkillsHash,
        workspaces: [...result.workspaces],
      },
    };
  },
);

function createSyncSkillsHandler(kind: "personal" | "workspace") {
  const route =
    kind === "personal"
      ? contract.syncPersonalSkills
      : contract.syncWorkspaceSkills;
  return hostBodyHandler(
    pathParamsOf(route),
    bodyResultOf(route),
    async ({ set }, { auth, params, body }, signal) => {
      const host = await set(
        resolveComputerUseHost$,
        {
          hostId: params.hostId,
          connectionGeneration: body.connectionGeneration,
          ...auth.identity,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!host || host.hostKind === "android") {
        return invalidConnection;
      }
      const result = await set(
        syncOwnedSkills$,
        {
          hostId: params.hostId,
          orgId: auth.identity.orgId,
          userId: auth.identity.userId,
          ...("workspaceId" in params
            ? { workspaceId: params.workspaceId }
            : {}),
          skillsHash: body.skillsHash,
          skills: body.skills,
        },
        signal,
      );
      signal.throwIfAborted();
      if (result.status === "not_found") {
        return notFound(
          kind === "personal"
            ? "Computer-use host not found"
            : "Workspace not found",
        );
      }
      return {
        status: 200 as const,
        body: { changed: result.changed, revision: result.revision },
      };
    },
  );
}

const syncPersonalSkills$ = createSyncSkillsHandler("personal");
const syncWorkspaceSkillsRoute$ = createSyncSkillsHandler("workspace");

export const deviceHostHandlers: Readonly<
  Record<
    keyof typeof deviceNodeContract,
    Command<Promise<unknown>, [AbortSignal]>
  >
> = {
  register: hostRoute(register$),
  state: stateHandlers.v3,
  realtimeToken: realtimeTokenHandlers.v3,
  unregister: unregisterHandlers.v3,
};

export const computerUseSessionHostRoutes: readonly RouteEntry[] = [
  { route: contract.enroll, handler: enrollRoute(enroll$) },
  { route: contract.register, handler: deviceHostHandlers.register },
  { route: contract.state, handler: stateHandlers.installed },
  { route: contract.v3Access, handler: hostRoute(v3Access$) },
  { route: contract.realtimeToken, handler: realtimeTokenHandlers.installed },
  { route: contract.stop, handler: unregisterHandlers.installed },
  { route: contract.revoke, handler: hostRoute(revoke$) },
  { route: contract.workspaces, handler: hostRoute(hostWorkspaces$) },
  {
    route: contract.syncPersonalSkills,
    handler: hostRoute(syncPersonalSkills$),
  },
  {
    route: contract.syncWorkspaceSkills,
    handler: hostRoute(syncWorkspaceSkillsRoute$),
  },
];
