import { nodeMemberVersions$ } from "../services/node-access-versions";
import { redeemStreamPairing$ } from "../services/node-stream-pairing";
import { nodeCredentials } from "../services/pipe-grant";
import {
  NODE_RENDEZVOUS_CAPABILITY,
  NODE_TUNNEL_CAPABILITY,
  NODE_V3_PRESENCE,
  supportsTunnelV3,
  v3HostCapabilities,
  NODE_TUNNEL_V3_CAPABILITY,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { REMOTE_SHARE_CAPABILITY } from "@okouai/api-contracts/contracts/remote-devices";
import { trace } from "@opentelemetry/api";
import { desktopUpgradeRequired } from "../../lib/desktop-compatibility";
import { logger } from "../../lib/log";
import {
  command,
  type Command,
  type Computed,
  type Getter,
  type Setter,
} from "ccstate";
import { computerUseSessionHostsContract as contract } from "@okouai/api-contracts/contracts/computer-use";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import {
  computerUseHostChannelName,
  computerUseCommandsChangedEvent,
} from "@okouai/api-contracts/contracts/realtime";

import { httpError, notFound, providerUnavailable } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import {
  organizationAuthContext$,
  requiredAuthContext$,
  setAuthContext$,
} from "../auth/auth-context";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { authorization$, cfIpCountry$, setResHeader$ } from "../context/hono";
import { clerkRateLimit, clerkReadUnavailable } from "../external/clerk";
import {
  createComputerUseHostRealtimeToken,
  publishUserSignal,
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
  enrollNodeComputerUseHost$,
  startComputerUseHost$,
  startNodeComputerUseHost$,
  revokeNodeComputerUseHost$,
  heartbeatComputerUseHost$,
  stopComputerUseHost$,
  claimNextComputerUseHostCommand$,
} from "../services/computer-use.service";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import {
  isTunnelV3Enabled,
  resolveIrohRelaySession$,
} from "../services/iroh-transport";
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
const invalidIrohTransport = Object.freeze({
  status: 403 as const,
  body: {
    error: {
      code: "INVALID_IROH_TRANSPORT",
      message: "Invalid iroh endpoint proof or relay URL",
    },
  },
});
const L = logger("ComputerUseConnection");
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
      userId: auth.userId,
      orgId: auth.orgId,
    },
    signal,
  );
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

// Select the host transport once per registration. State updates cannot
// bring a Pipe socket back into a native-only generation.
const registrationCapabilities$ = command(
  async (
    { set },
    identity: { orgId: string; userId: string },
    advertised: readonly string[],
    signal: AbortSignal,
  ) => {
    const capabilities = advertised.filter((name) => {
      return name !== NODE_RENDEZVOUS_CAPABILITY;
    });
    // A shared Node serves callers with independent transport selections.
    // The owner's switch cannot remove another caller's V2 registration.
    if (
      !supportsTunnelV3(capabilities) ||
      capabilities.includes(REMOTE_SHARE_CAPABILITY)
    ) {
      return capabilities;
    }
    const flags = await set(
      loadUserFeatureSwitchContext$,
      identity.orgId,
      identity.userId,
      signal,
    );
    signal.throwIfAborted();
    return isTunnelV3Enabled(flags)
      ? v3HostCapabilities(capabilities)
      : capabilities;
  },
);

const registerBody$ = bodyResultOf(contract.register);
const register$ = command(
  async ({ get, set }, auth: HostRouteAuth, signal: AbortSignal) => {
    const body = await get(registerBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const supportedCapabilities = await set(
      registrationCapabilities$,
      auth.identity,
      body.data.supportedCapabilities,
      signal,
    );
    signal.throwIfAborted();
    const rendezvous =
      body.data.rendezvous &&
      supportedCapabilities.includes(NODE_TUNNEL_CAPABILITY) &&
      body.data.livenessMode === "presence" &&
      body.data.presenceOnly &&
      supportedCapabilities.length < 50;
    if (rendezvous) {
      supportedCapabilities.push(NODE_RENDEZVOUS_CAPABILITY);
    }
    const registration = { ...body.data, supportedCapabilities };
    const result =
      auth.kind === "node"
        ? await set(
            startNodeComputerUseHost$,
            {
              ...registration,
              hostId: auth.identity.boundHostId,
              userId: auth.identity.userId,
              orgId: auth.identity.orgId,
              credentialHash: auth.identity.credentialHash,
            },
            signal,
          )
        : await set(
            startComputerUseHost$,
            { ...registration, ...auth.identity },
            signal,
          );
    if (result.status === "computer_limit_reached") {
      return computerLimitReached(result.limit);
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
    const wantsIrohRelay =
      Boolean(body.data.irohTransport) ||
      supportedCapabilities.includes(NODE_TUNNEL_V3_CAPABILITY);
    const relaySession = wantsIrohRelay
      ? await set(
          resolveIrohRelaySession$,
          {
            userId: auth.identity.userId,
            orgId: auth.identity.orgId,
            callerCountry: get(cfIpCountry$),
          },
          signal,
        )
      : null;
    signal.throwIfAborted();
    if (relaySession) {
      set(setResHeader$, "Cache-Control", "private, no-store");
    }
    return {
      status: 200 as const,
      body: {
        hostId: result.hostId,
        ...(result.livenessMode !== "heartbeat"
          ? { livenessMode: "presence" as const }
          : {}),
        ...(result.livenessMode === "presence-only"
          ? { presenceOnly: true }
          : {}),
        connectionGeneration: result.connectionGeneration,
        rendezvous: Boolean(rendezvous),
        ...(supportsTunnelV3(supportedCapabilities) &&
        result.livenessMode === "presence-only"
          ? {
              v3Channel: computerUseHostChannelName(
                auth.identity.userId,
                auth.identity.orgId,
                result.hostId,
                result.connectionGeneration,
              ),
            }
          : {}),
        ...(relaySession
          ? {
              irohRelays: [...relaySession.relayUrls],
              irohRelayToken: relaySession.relayToken,
            }
          : {}),
        commandNotifications: {
          channelName: computerUseHostChannelName(
            auth.identity.userId,
            auth.identity.orgId,
            result.hostId,
            result.connectionGeneration,
          ),
          eventName: computerUseCommandsChangedEvent,
        },
      },
    };
  },
);

function createHeartbeatHandler(
  route: typeof contract.heartbeat | typeof contract.state,
  publishHostsChanged: boolean,
) {
  return hostBodyHandler(
    pathParamsOf(route),
    bodyResultOf(route),
    async ({ get, set }, { auth, params, body }, signal) => {
      const result = await set(
        heartbeatComputerUseHost$,
        { ...params, ...body, ...auth.identity },
        signal,
      );
      signal.throwIfAborted();
      if (result.status === "invalid_connection") {
        return invalidConnection;
      }
      if (result.status === "invalid_iroh_transport") {
        return invalidIrohTransport;
      }
      const wantsIrohRelay =
        Boolean(body.irohTransport) ||
        body.supportedCapabilities.includes(NODE_TUNNEL_V3_CAPABILITY);
      const relaySession = wantsIrohRelay
        ? await set(
            resolveIrohRelaySession$,
            {
              userId: auth.identity.userId,
              orgId: auth.identity.orgId,
              callerCountry: get(cfIpCountry$),
            },
            signal,
          )
        : null;
      signal.throwIfAborted();
      if (relaySession) {
        set(setResHeader$, "Cache-Control", "private, no-store");
      }
      if (publishHostsChanged) {
        await publishUserSignal(
          [auth.identity.userId],
          "computerUseHostsChanged",
        );
        signal.throwIfAborted();
      }
      return {
        status: 200 as const,
        body: {
          ok: true as const,
          hostId: result.hostId,
          hasPendingCommands: result.hasPendingCommands,
          ...(relaySession
            ? {
                irohRelays: [...relaySession.relayUrls],
                irohRelayToken: relaySession.relayToken,
              }
            : {}),
        },
      };
    },
  );
}

const heartbeat$ = createHeartbeatHandler(contract.heartbeat, false);
const state$ = createHeartbeatHandler(contract.state, true);

const rendezvous$ = hostBodyHandler(
  pathParamsOf(contract.rendezvous),
  bodyResultOf(contract.rendezvous),
  async ({ set }, { auth, params, body }, signal) => {
    const authority = { ...params, ...body, ...auth.identity };
    const host = await set(resolveComputerUseHost$, authority, signal);
    if (!host?.supportedCapabilities.includes(NODE_RENDEZVOUS_CAPABILITY)) {
      return invalidConnection;
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    return { status: 200 as const, body: nodeCredentials(authority) };
  },
);
const v3Access$ = hostBodyHandler(
  pathParamsOf(contract.v3Access),
  bodyResultOf(contract.v3Access),
  async ({ set }, { auth, params, body }, signal) => {
    const host = await set(
      resolveComputerUseHost$,
      { ...auth.identity, ...params, ...body },
      signal,
    );
    if (!host?.supportedCapabilities.includes(NODE_V3_PRESENCE)) {
      return invalidConnection;
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    return {
      status: 200 as const,
      body: {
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
const v3Pair$ = hostBodyHandler(
  pathParamsOf(contract.v3Pair),
  bodyResultOf(contract.v3Pair),
  async ({ set }, { auth, params, body }, signal) => {
    const authority = {
      ...auth.identity,
      ...params,
      connectionGeneration: body.connectionGeneration,
    };
    const host = await set(resolveComputerUseHost$, authority, signal);
    if (!host?.supportedCapabilities.includes(NODE_V3_PRESENCE)) {
      return invalidConnection;
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    const pairingKey = await set(
      redeemStreamPairing$,
      authority,
      body.ticketId,
      signal,
    );
    return pairingKey
      ? { status: 200 as const, body: { pairingKey } }
      : invalidConnection;
  },
);
const realtimeToken$ = hostBodyHandler(
  pathParamsOf(contract.realtimeToken),
  bodyResultOf(contract.realtimeToken),
  async ({ set }, { auth, params, body }, signal) => {
    const authority = { ...params, ...body, ...auth.identity };
    const host = await set(resolveComputerUseHost$, authority, signal);
    if (
      !host ||
      (host.supportedCapabilities.includes(NODE_RENDEZVOUS_CAPABILITY) &&
        !host.supportedCapabilities.includes(NODE_V3_PRESENCE))
    ) {
      return invalidConnection;
    }
    const token = await createComputerUseHostRealtimeToken(
      authority,
      signal,
      host.supportedCapabilities.includes(NODE_V3_PRESENCE),
    );
    return { status: 200 as const, body: token };
  },
);

const connectionEvent$ = hostBodyHandler(
  pathParamsOf(contract.connectionEvent),
  bodyResultOf(contract.connectionEvent),
  async ({ set }, { auth, params, body }, signal) => {
    const host = await set(
      resolveComputerUseHost$,
      {
        ...params,
        ...auth.identity,
        connectionGeneration: body.connectionGeneration,
      },
      signal,
    );
    if (!host) {
      return invalidConnection;
    }
    const span = trace
      .getTracer("computer-use")
      .startSpan("computer_use.notification.transition", {
        attributes: {
          "computer_use.host_id": host.id,
          "computer_use.connection_generation": host.connectionGeneration,
          "computer_use.app_version": host.appVersion,
          "computer_use.liveness_mode": host.livenessMode,
          "computer_use.notification.event": body.event,
          ...(body.reasonCode === undefined
            ? {}
            : {
                "computer_use.notification.reason_code": body.reasonCode,
              }),
        },
      });
    span.end();
    L.debug("Desktop notification connection transition", {
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      appVersion: host.appVersion,
      mode: host.livenessMode,
      source: "desktop_sdk",
      event: body.event,
      reasonCode: body.reasonCode,
    });
    return { status: 204 as const, body: undefined };
  },
);

const stop$ = hostBodyHandler(
  pathParamsOf(contract.stop),
  bodyResultOf(contract.stop),
  async ({ set }, { auth, params, body }, signal) => {
    const result = await set(
      stopComputerUseHost$,
      { ...params, ...body, ...auth.identity },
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

const next$ = hostBodyHandler(
  pathParamsOf(contract.next),
  bodyResultOf(contract.next),
  async ({ set }, { auth, params, body }, signal) => {
    const result = await set(
      claimNextComputerUseHostCommand$,
      { ...params, ...body, ...auth.identity },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "upgrade_required") {
      return desktopUpgradeRequired(result.minimumSupportedVersion);
    }
    if (result.status === "invalid_connection") {
      return invalidConnection;
    }
    return { status: 200 as const, body: { status: "idle" as const } };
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
      if (!host) {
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

export const computerUseSessionHostRoutes: readonly RouteEntry[] = [
  { route: contract.enroll, handler: enrollRoute(enroll$) },
  { route: contract.register, handler: hostRoute(register$) },
  { route: contract.heartbeat, handler: hostRoute(heartbeat$) },
  { route: contract.state, handler: hostRoute(state$) },
  { route: contract.rendezvous, handler: hostRoute(rendezvous$) },
  { route: contract.v3Access, handler: hostRoute(v3Access$) },
  { route: contract.v3Pair, handler: hostRoute(v3Pair$) },
  { route: contract.realtimeToken, handler: hostRoute(realtimeToken$) },
  { route: contract.connectionEvent, handler: hostRoute(connectionEvent$) },
  { route: contract.stop, handler: hostRoute(stop$) },
  { route: contract.revoke, handler: hostRoute(revoke$) },
  {
    route: contract.next,
    handler: hostRoute(next$),
  },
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
