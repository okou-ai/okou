import { nodeMemberVersions$ } from "../services/node-access-versions";
import { number } from "zod";
import {
  type IrohHostTransport,
  NODE_V3_PRESENCE,
  NODE_TUNNEL_V3_CAPABILITY,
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
import { authorization$, setResHeader$ } from "../context/hono";
import { clerkRateLimit, clerkReadUnavailable } from "../external/clerk";
import {
  computerUseHostRealtime,
  createNodePresenceToken$,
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
  access: "session" | "session-or-node",
  handler$: Command<Promise<T>, [HostRouteAuth, AbortSignal]>,
) {
  return withClerkErrorMapping(
    command(async ({ set }, signal: AbortSignal) => {
      const authResult = await set(resolveHostRouteAuth$, signal);
      if (!authResult.ok) {
        return authResult.response;
      }
      if (access === "session" && authResult.auth.kind !== "session") {
        return httpError(403, "FORBIDDEN", "A user session is required");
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

// Both the path-based API and v3 call the device ID "hostId" on the wire.
type ConnectionFields<T> = Omit<T, "hostId"> & {
  readonly deviceId: string;
};

function connectionFields<T extends { readonly hostId: string }>({
  hostId: deviceId,
  ...fields
}: T): ConnectionFields<T> {
  return { ...fields, deviceId };
}

function nodeConnectionMismatch(
  auth: HostRouteAuth,
  deviceId: string,
): boolean {
  return auth.kind === "node" && auth.identity.boundDeviceId !== deviceId;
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
      readonly params: ConnectionFields<TParams>;
      readonly body: TBody;
    },
    signal: AbortSignal,
  ) => Promise<TResult>,
) {
  return command(async (ctx, auth: HostRouteAuth, signal: AbortSignal) => {
    const params = connectionFields(ctx.get(params$));
    if (nodeConnectionMismatch(auth, params.deviceId)) {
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

// Installed clients put the device ID in the path. The shared v3 routes
// carry it in the validated body, with exactly the same authority checks.
function registrationHandlers<
  TV3Body extends { hostId: string; endpointId?: string },
  TResult,
>(
  params$: Computed<{ hostId: string }>,
  body$: Computed<
    Promise<BodyResult<Omit<TV3Body, "hostId"> & { endpointId: string }>>
  >,
  v3Body$: Computed<Promise<BodyResult<TV3Body>>>,
  run: (
    ctx: { readonly get: Getter; readonly set: Setter },
    input: {
      auth: HostRouteAuth;
      body: ConnectionFields<TV3Body> & { endpointId: string };
    },
    signal: AbortSignal,
  ) => Promise<TResult>,
) {
  return {
    installed: hostRoute(
      "session-or-node",
      hostBodyHandler(params$, body$, (ctx, { auth, params, body }, signal) => {
        return run(
          ctx,
          { auth, body: { ...body, deviceId: params.deviceId } },
          signal,
        );
      }),
    ),
    v3: hostRoute(
      "session-or-node",
      command(async (ctx, auth: HostRouteAuth, signal: AbortSignal) => {
        const body = await ctx.get(v3Body$);
        signal.throwIfAborted();
        if (!body.ok) {
          return body.response;
        }
        const fields = connectionFields(body.data);
        if (nodeConnectionMismatch(auth, fields.deviceId)) {
          return forbiddenHost;
        }
        const { endpointId } = fields;
        if (!endpointId) {
          return invalidConnection;
        }
        return run(ctx, { auth, body: { ...fields, endpointId } }, signal);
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
      hostId: result.deviceId,
      hostCredential: result.hostCredential,
    },
  };
});

const hostRelay$ = command(
  async (
    { set },
    auth: HostRouteAuth,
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
      {
        userId: auth.identity.userId,
        orgId: auth.identity.orgId,
        ...(auth.kind === "node"
          ? { deviceId: auth.identity.boundDeviceId }
          : {}),
      },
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
    const hostKind =
      registration.hostKind ??
      (auth.kind === "node" ? "standalone" : "desktop");
    const result =
      auth.kind === "node"
        ? await set(
            startNodeComputerUseHost$,
            {
              ...registration,
              hostKind,
              deviceId: auth.identity.boundDeviceId,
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
              hostKind,
              ...auth.identity,
            },
            signal,
          );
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
        hostId: result.deviceId,
        endpointId: result.endpointId,
        rendezvous: false as const,
        v3Channel: computerUseHostRealtime({
          hostKind,
          userId: auth.identity.userId,
          orgId: auth.identity.orgId,
          deviceId: result.deviceId,
          endpointId: result.endpointId,
        }).channelName,
        ...relay,
      },
    };
  },
);

// Installed hosts that omit endpointId need a terminal response to re-register.
// Use the same schemas for v3 dispatch and the authenticated device handlers.
export const deviceHostRouteContracts = Object.freeze({
  register: deviceNodeContract.register,
  state: Object.freeze({
    ...deviceNodeContract.state,
    body: deviceNodeContract.state.body.partial({ endpointId: true }),
  }),
  realtimeToken: Object.freeze({
    ...deviceNodeContract.realtimeToken,
    body: deviceNodeContract.realtimeToken.body.partial({ endpointId: true }),
  }),
  unregister: Object.freeze({
    ...deviceNodeContract.unregister,
    body: deviceNodeContract.unregister.body.partial({ endpointId: true }),
  }),
});

const stateHandlers = registrationHandlers(
  pathParamsOf(contract.state),
  bodyResultOf(contract.state),
  bodyResultOf(deviceHostRouteContracts.state),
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
        hostId: result.deviceId,
        ...relay,
      },
    };
  },
);

// Installed hosts treat HOST_CONNECTION_INVALID as terminal and re-register
// to receive the upgrade requirement. A generic 400 would leave them polling.
const v3AccessRoute = Object.freeze({
  ...contract.v3Access,
  body: contract.v3Access.body.partial({ endpointId: true }),
});
const v3Access$ = hostBodyHandler(
  pathParamsOf(v3AccessRoute),
  bodyResultOf(v3AccessRoute),
  async ({ set }, { auth, params, body }, signal) => {
    if (!body.endpointId) {
      return invalidConnection;
    }
    const host = await set(
      resolveComputerUseHost$,
      { ...auth.identity, ...params, endpointId: body.endpointId },
      signal,
    );
    if (
      !host?.supportedCapabilities.includes(NODE_V3_PRESENCE) ||
      requiredHostUpgrade(host)
    ) {
      return invalidConnection;
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    return {
      status: 200 as const,
      body: {
        control: host.controlRevocation,
        network: host.networkRevocation,
        endpointId: body.endpointId,
        ...(host.supportedCapabilities.includes(REMOTE_SHARE_CAPABILITY)
          ? { members: await set(nodeMemberVersions$, host.id, signal) }
          : {}),
      },
    };
  },
);
const realtimeTokenHandlers = registrationHandlers(
  pathParamsOf(contract.realtimeToken),
  bodyResultOf(contract.realtimeToken),
  bodyResultOf(deviceHostRouteContracts.realtimeToken),
  async ({ set }, { auth, body }, signal) => {
    const authority = { ...body, ...auth.identity };
    const host = await set(resolveComputerUseHost$, authority, signal);
    if (!host) {
      return invalidConnection;
    }
    const target = {
      ...authority,
      hostKind: host.hostKind,
    };
    const { channelName, clientId } = computerUseHostRealtime(target);
    const token = await set(
      createNodePresenceToken$,
      channelName,
      clientId,
      signal,
    );
    // An idle host can renew its presence indefinitely without a state change.
    // Keep its subscription alive to deliver the update on this endpoint.
    if (
      host.supportedCapabilities.includes(REMOTE_UPDATE_CAPABILITY) &&
      requiredHostUpgrade(host)
    ) {
      set(publishRequiredComputerUpdateSafely$, target);
    }
    return { status: 200 as const, body: token };
  },
);

type DeviceHostHandler = Command<Promise<unknown>, [AbortSignal]>;

// Pre-endpoint Desktop installations send one last stop while handling 426.
// A generation cannot identify the current endpoint. Acknowledge the session
// without touching host state. Remove once these installations have drained.
const generationStopRoute = Object.freeze({
  ...deviceNodeContract.unregister,
  body: deviceNodeContract.unregister.body
    .pick({ hostId: true })
    .extend({ connectionGeneration: number().int().positive() }),
});
const generationStopBody$ = bodyResultOf(generationStopRoute);
export const desktopGenerationStop: {
  readonly body: typeof generationStopRoute.body;
  readonly handler: DeviceHostHandler;
} = Object.freeze({
  body: generationStopRoute.body,
  handler: hostRoute(
    "session",
    command(async ({ get }, _auth: HostRouteAuth, signal: AbortSignal) => {
      const body = await get(generationStopBody$);
      signal.throwIfAborted();
      if (!body.ok) {
        return body.response;
      }
      return {
        status: 200 as const,
        body: { ok: true as const, hostId: body.data.hostId },
      };
    }),
  ),
});

const unregisterHandlers = registrationHandlers(
  pathParamsOf(contract.stop),
  bodyResultOf(contract.stop),
  bodyResultOf(deviceHostRouteContracts.unregister),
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
      body: { ok: true as const, hostId: result.deviceId },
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
        deviceId: params.deviceId,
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
      body: { ok: true as const, hostId: result.deviceId },
    };
  },
);

const workspacesParams$ = pathParamsOf(contract.workspaces);
const hostWorkspaces$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const params = connectionFields(get(workspacesParams$));
    if (nodeConnectionMismatch(auth, params.deviceId)) {
      return forbiddenHost;
    }
    const result = await set(
      listHostWorkspaceTargets$,
      {
        deviceId: params.deviceId,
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
      const authority = {
        deviceId: params.deviceId,
        endpointId: body.endpointId,
        ...auth.identity,
      };
      const host = await set(resolveComputerUseHost$, authority, signal);
      signal.throwIfAborted();
      if (!host || host.hostKind === "android") {
        return invalidConnection;
      }
      const result = await set(
        syncOwnedSkills$,
        {
          ...params,
          ...authority,
          skillsHash: body.skillsHash,
          skills: body.skills,
        },
        signal,
      );
      signal.throwIfAborted();
      if (result.status === "invalid_connection") {
        return invalidConnection;
      }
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
  Record<keyof typeof deviceNodeContract, DeviceHostHandler>
> = {
  register: hostRoute("session-or-node", register$),
  state: stateHandlers.v3,
  realtimeToken: realtimeTokenHandlers.v3,
  unregister: unregisterHandlers.v3,
};

export const computerUseSessionHostRoutes: readonly RouteEntry[] = [
  { route: contract.enroll, handler: enrollRoute(enroll$) },
  { route: contract.register, handler: deviceHostHandlers.register },
  { route: contract.state, handler: stateHandlers.installed },
  {
    route: v3AccessRoute,
    handler: hostRoute("session-or-node", v3Access$),
  },
  { route: contract.realtimeToken, handler: realtimeTokenHandlers.installed },
  { route: contract.stop, handler: unregisterHandlers.installed },
  { route: contract.revoke, handler: hostRoute("session-or-node", revoke$) },
  {
    route: contract.workspaces,
    handler: hostRoute("session", hostWorkspaces$),
  },
  {
    route: contract.syncPersonalSkills,
    handler: hostRoute("session", syncPersonalSkills$),
  },
  {
    route: contract.syncWorkspaceSkills,
    handler: hostRoute("session", syncWorkspaceSkillsRoute$),
  },
];
