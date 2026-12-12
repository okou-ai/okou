import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";
import {
  NODE_TUNNEL_CAPABILITY,
  nodeTunnelContract,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { publishComputerUsePipeWake } from "../external/realtime";
import { notFound } from "../../lib/error";
import {
  resolveDirectoryPipeAccess$,
  resolveLoopbackNodeAccess$,
  resolvePipeGrantAccess$,
  resolveRunThreadContext$,
} from "../services/computer-use.service";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { nodeTicketPublicKeys, signNodeTicket } from "../services/node-ticket";
import { createPipeGrant, pipeRelayUrl } from "../services/pipe-grant";
import type { RouteEntry } from "../route-entry";
import { commandTarget$ } from "./computer-use";

/**
 * Port signed into tunnel pipe grants. A tunnel pipe carries the session
 * itself and opens no TCP port on the node; the relay only needs both ends to
 * sign the same value.
 */
const TUNNEL_PIPE_PORT = 1;
/** Browser relay pipes match the directory-pipe lifetime. */
const BROWSER_PIPE_MAX_TTL_SECONDS = 15 * 60;
/** Services a browser session may use; exec and TCP stay CLI-only. */
function isBrowserService(service: NodeTunnelService): boolean {
  return service === "svc:meta" || service === "svc:fs";
}

const deviceAccessRequired = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      code: "REMOTE_DEVICE_ACCESS_REQUIRED",
      message: "Device access approval is required to reach this computer",
    }),
  }),
});

const servicesNotAllowed = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      code: "FORBIDDEN",
      message: "Browser sessions can only use the meta and fs services",
    }),
  }),
});

const hostOffline = Object.freeze({
  status: 409 as const,
  body: Object.freeze({
    error: Object.freeze({
      code: "HOST_OFFLINE",
      message: "The computer is offline",
    }),
  }),
});

/**
 * The `nodeTunnel` switch is off for this user: answer like a host that
 * predates the tunnel, so the App and CLI keep their legacy paths. It shares
 * `NODE_TUNNEL_UNSUPPORTED` with `tunnelUnsupported` on purpose, so the client
 * fallbacks for that code cannot be removed while the switch is still off for
 * anyone.
 */
const tunnelDisabled = Object.freeze({
  status: 409 as const,
  body: Object.freeze({
    error: Object.freeze({
      code: "NODE_TUNNEL_UNSUPPORTED",
      message: "The node tunnel is not enabled for this account",
    }),
  }),
});

const featureContext$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);

// N2: remove, with the NODE_TUNNEL_UNSUPPORTED contract response. Old
// Desktop/Gateway -> new API: a host from before the node tunnel keeps the
// legacy transports. Gate: the minimum supported Desktop/Gateway release
// includes the node tunnel; the App and CLI fallbacks go at the same time.
const tunnelUnsupported = Object.freeze({
  status: 409 as const,
  body: Object.freeze({
    error: Object.freeze({
      code: "NODE_TUNNEL_UNSUPPORTED",
      message: "This computer does not support the node tunnel yet",
    }),
  }),
});

type NodeAccess =
  | {
      readonly status: "allowed";
      readonly hostId: string;
      readonly connectionGeneration: number;
      readonly localPort: number | null;
      readonly maxTtlSeconds: number | undefined;
      readonly browser: boolean;
      /** The calling run, for agent tokens. */
      readonly runId: string | null;
    }
  /** Unapproved own host: a ticket for the loopback link only, no relay pipe. */
  | {
      readonly status: "loopback";
      readonly hostId: string;
      readonly localPort: number;
    }
  | { readonly status: "denied"; readonly response: NodeAccessDenied };

type NodeAccessDenied =
  | typeof deviceAccessRequired
  | typeof hostOffline
  | typeof tunnelUnsupported
  | ReturnType<typeof notFound>;

/**
 * Applies the existing access rules: browser sessions follow the folder
 * browsing rule (Remote Device access approval) and agent tokens the pipe
 * grant rule. The host only has to advertise `node.tunnel.v2`. Without
 * approval, a browser may still reach its own host over the loopback link:
 * the same machine is trusted, and only the network path (relay) needs
 * approval. The ticket carries the same browser services as an approved one;
 * access to a host is never narrowed to some of its paths or operations.
 */
const resolveNodeAccess$ = command(
  async (
    { get, set },
    connectionId: string,
    signal: AbortSignal,
  ): Promise<NodeAccess> => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "agent") {
      const access = await set(
        resolveDirectoryPipeAccess$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          targetHostId: connectionId,
          requiredCapability: NODE_TUNNEL_CAPABILITY,
        },
        signal,
      );
      signal.throwIfAborted();
      switch (access.status) {
        case "not_found": {
          return {
            status: "denied",
            response: notFound("Remote Device connection not found"),
          };
        }
        case "device_access_required": {
          const local = await set(
            resolveLoopbackNodeAccess$,
            {
              orgId: auth.orgId,
              userId: auth.userId,
              targetHostId: connectionId,
              requiredCapability: NODE_TUNNEL_CAPABILITY,
            },
            signal,
          );
          signal.throwIfAborted();
          if (local.status === "allowed") {
            return {
              status: "loopback",
              hostId: local.hostId,
              localPort: local.localPort,
            };
          }
          // N2: remove. Lets the browser fall back to the legacy Desktop
          // loopback server, which also needed no approval. Gate: the minimum
          // supported Desktop release includes the node tunnel.
          if (local.status === "host_unsupported") {
            return { status: "denied", response: tunnelUnsupported };
          }
          return { status: "denied", response: deviceAccessRequired };
        }
        case "host_offline": {
          return { status: "denied", response: hostOffline };
        }
        case "host_unsupported": {
          return { status: "denied", response: tunnelUnsupported };
        }
        case "allowed": {
          return {
            status: "allowed",
            hostId: access.hostId,
            connectionGeneration: access.connectionGeneration,
            localPort: access.localPort,
            maxTtlSeconds: access.maxTtlSeconds,
            browser: true,
            runId: null,
          };
        }
      }
    }

    const target = await set(commandTarget$, connectionId, signal);
    if (!target.targetHostId || !target.runId) {
      return { status: "denied", response: deviceAccessRequired };
    }
    const access = await set(
      resolvePipeGrantAccess$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        runId: target.runId,
        deviceMode: target.deviceMode ?? false,
        targetHostId: target.targetHostId,
        requiredCapability: NODE_TUNNEL_CAPABILITY,
      },
      signal,
    );
    signal.throwIfAborted();
    switch (access.status) {
      case "not_authorized": {
        return { status: "denied", response: deviceAccessRequired };
      }
      case "host_offline": {
        return { status: "denied", response: hostOffline };
      }
      case "host_unsupported": {
        return { status: "denied", response: tunnelUnsupported };
      }
      case "allowed": {
        return {
          status: "allowed",
          hostId: access.hostId,
          connectionGeneration: access.connectionGeneration,
          localPort: access.localPort,
          maxTtlSeconds: access.maxTtlSeconds,
          browser: false,
          runId: target.runId,
        };
      }
    }
  },
);

const keysInner$ = command(({ set }, _signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "public, max-age=300");
  return { status: 200 as const, body: { keys: nodeTicketPublicKeys() } };
});

const createTicketBody$ = bodyResultOf(nodeTunnelContract.createTicket);

const createTicketInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const body = await get(createTicketBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const features = await get(featureContext$);
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.NodeTunnel, features)) {
      return tunnelDisabled;
    }
    const auth = get(organizationAuthContext$);
    if (
      auth.tokenType !== "agent" &&
      body.data.services.some((service) => {
        return !isBrowserService(service);
      })
    ) {
      return servicesNotAllowed;
    }

    const access = await set(
      resolveNodeAccess$,
      body.data.connectionId,
      signal,
    );
    signal.throwIfAborted();
    if (access.status === "denied") {
      return access.response;
    }

    const loopbackOnly = access.status === "loopback";
    const runId = access.status === "allowed" ? access.runId : null;
    const thread = runId
      ? await set(
          resolveRunThreadContext$,
          { orgId: auth.orgId, userId: auth.userId, runId },
          signal,
        )
      : null;
    signal.throwIfAborted();
    const { ticket, ticketExp } = signNodeTicket({
      nodeId: access.hostId,
      orgId: auth.orgId,
      userId: auth.userId,
      scope: body.data.services,
      maxTtlSeconds: loopbackOnly ? undefined : access.maxTtlSeconds,
      loopbackOnly,
    });
    return {
      status: 200 as const,
      body: {
        ticket,
        ticketExp,
        nodeId: access.hostId,
        localPort: access.localPort,
        ...(thread ? { threadId: thread.threadId } : {}),
        ...(thread?.threadTitle ? { threadTitle: thread.threadTitle } : {}),
      },
    };
  },
);

const createPipeBody$ = bodyResultOf(nodeTunnelContract.createPipe);

const createPipeInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(createPipeBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const features = await get(featureContext$);
  signal.throwIfAborted();
  if (!isFeatureEnabled(FeatureSwitchKey.NodeTunnel, features)) {
    return tunnelDisabled;
  }
  const auth = get(organizationAuthContext$);
  const access = await set(resolveNodeAccess$, body.data.connectionId, signal);
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  // The relay reaches the node over the network, which needs approval.
  if (access.status === "loopback") {
    return deviceAccessRequired;
  }

  const grant = createPipeGrant({
    mode: "tunnel",
    orgId: auth.orgId,
    userId: auth.userId,
    port: TUNNEL_PIPE_PORT,
    maxTtlSeconds: access.browser
      ? Math.min(
          BROWSER_PIPE_MAX_TTL_SECONDS,
          access.maxTtlSeconds ?? BROWSER_PIPE_MAX_TTL_SECONDS,
        )
      : access.maxTtlSeconds,
  });
  const relayUrl = pipeRelayUrl();
  await publishComputerUsePipeWake(
    {
      userId: auth.userId,
      orgId: auth.orgId,
      hostId: access.hostId,
      connectionGeneration: access.connectionGeneration,
    },
    {
      pipeId: grant.pipeId,
      sub: grant.sub,
      port: grant.port,
      exp: grant.exp,
      hostSig: grant.hostSig,
      mode: "tunnel",
      relayUrl,
    },
  );
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      mode: "tunnel" as const,
      pipeId: grant.pipeId,
      sub: grant.sub,
      port: grant.port,
      exp: grant.exp,
      clientSig: grant.clientSig,
      relayUrl,
    },
  };
});

// Browser sessions and agent tokens share these routes. The required
// capability applies only to agent tokens, so the CLI keeps the same
// `computer-use:shell:write` requirement as Shell pipes.
const nodeTunnelAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session", "agent"],
  requiredCapability: "computer-use:shell:write",
} as const;

export const nodeTunnelRoutes: readonly RouteEntry[] = [
  { route: nodeTunnelContract.keys, handler: keysInner$ },
  {
    route: nodeTunnelContract.createTicket,
    handler: authRoute(nodeTunnelAuth, createTicketInner$),
  },
  {
    route: nodeTunnelContract.createPipe,
    handler: authRoute(nodeTunnelAuth, createPipeInner$),
  },
];
