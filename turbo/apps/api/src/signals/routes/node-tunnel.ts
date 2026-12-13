import { randomBytes, randomUUID } from "node:crypto";
import { sandboxNodeRoutes } from "./sandbox-node";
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
  resolveBrowserNodeAccess$,
  resolveLoopbackNodeAccess$,
  resolveAgentNodeAccess$,
  resolveRunThreadContext$,
} from "../services/computer-use.service";

import { nodeTicketPublicKeys, signNodeTicket } from "../services/node-ticket";
import { createPipeGrant, pipeRelayUrl } from "../services/pipe-grant";
import type { RouteEntry } from "../route-entry";
import { commandTarget$ } from "./computer-use";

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

const hostUnsupported = Object.freeze({
  status: 409 as const,
  body: {
    error: {
      code: "HOST_UNSUPPORTED",
      message: "This computer does not support the requested service.",
    },
  },
});

type NodeAccess =
  | {
      readonly status: "allowed";
      readonly hostId: string;
      readonly connectionGeneration: number;
      readonly localPort: number | null;
      readonly maxTtlSeconds: number | undefined;
      readonly accessDeadline: number | undefined;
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
  | typeof hostUnsupported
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
    desktopOnly?: boolean,
  ): Promise<NodeAccess> => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "agent") {
      const access = await set(
        resolveBrowserNodeAccess$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          targetHostId: connectionId,
          requiredCapability: NODE_TUNNEL_CAPABILITY,
          desktopOnly: desktopOnly === true,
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
          return { status: "denied", response: deviceAccessRequired };
        }
        case "host_offline": {
          return { status: "denied", response: hostOffline };
        }
        case "host_unsupported": {
          return { status: "denied", response: hostUnsupported };
        }
        case "allowed": {
          return {
            status: "allowed",
            hostId: access.hostId,
            connectionGeneration: access.connectionGeneration,
            localPort: access.localPort,
            maxTtlSeconds: access.maxTtlSeconds,
            accessDeadline: access.accessDeadline,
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
      resolveAgentNodeAccess$,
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
        return { status: "denied", response: hostUnsupported };
      }
      case "allowed": {
        return {
          status: "allowed",
          hostId: access.hostId,
          connectionGeneration: access.connectionGeneration,
          localPort: access.localPort,
          maxTtlSeconds: access.maxTtlSeconds,
          accessDeadline: access.accessDeadline,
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
      accessDeadline: loopbackOnly ? undefined : access.accessDeadline,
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

  const access = await set(resolveNodeAccess$, body.data.connectionId, signal);
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  // The relay reaches the node over the network, which needs approval.
  if (access.status === "loopback") {
    return deviceAccessRequired;
  }

  return set(wakePipe$, access, undefined, signal);
});

const desktopBody$ = bodyResultOf(nodeTunnelContract.openDesktop);

const openDesktopInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(desktopBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const access = await set(
    resolveNodeAccess$,
    body.data.connectionId,
    signal,
    true,
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  if (access.status !== "allowed") {
    return deviceAccessRequired;
  }

  const auth = get(organizationAuthContext$);
  const ticketId = randomUUID();
  const pairingKey = randomBytes(32).toString("base64url");
  const ticket = signNodeTicket({
    nodeId: access.hostId,
    orgId: auth.orgId,
    userId: auth.userId,
    scope: ["svc:vnc"],
    ticketId,
    maxTtlSeconds: access.maxTtlSeconds,
    accessDeadline: access.accessDeadline,
    loopbackOnly: false,
  });
  const pipe = await set(wakePipe$, access, { ticketId, pairingKey }, signal);
  signal.throwIfAborted();
  if (pipe.status !== 200) {
    return pipe;
  }
  return {
    status: 200 as const,
    body: {
      authorization: {
        ...ticket,
        nodeId: access.hostId,
        localPort: access.localPort,
      },
      grant: pipe.body,
      pairingKey,
    },
  };
});

const wakePipe$ = command(
  async (
    { get },
    access: Extract<NodeAccess, { status: "allowed" }>,
    desktop: { ticketId: string; pairingKey: string } | undefined,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const grant = createPipeGrant({
      orgId: auth.orgId,
      userId: auth.userId,
      maxTtlSeconds: access.browser
        ? Math.min(
            BROWSER_PIPE_MAX_TTL_SECONDS,
            access.maxTtlSeconds ?? BROWSER_PIPE_MAX_TTL_SECONDS,
          )
        : access.maxTtlSeconds,
    });
    const relayUrl = pipeRelayUrl();
    const published = await publishComputerUsePipeWake(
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
        ...(desktop ? { desktop } : {}),
        mode: "tunnel",
        relayUrl,
      },
    );
    signal.throwIfAborted();
    if (desktop && !published) {
      return {
        status: 503 as const,
        body: {
          error: {
            code: "DESKTOP_WAKE_FAILED",
            message: "Could not notify the desktop node",
          },
        },
      };
    }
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
  },
);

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
  ...sandboxNodeRoutes,
  { route: nodeTunnelContract.keys, handler: keysInner$ },
  {
    route: nodeTunnelContract.createTicket,
    handler: authRoute(nodeTunnelAuth, createTicketInner$),
  },
  {
    route: nodeTunnelContract.openDesktop,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session"],
      },
      openDesktopInner$,
    ),
  },
  {
    route: nodeTunnelContract.createPipe,
    handler: authRoute(nodeTunnelAuth, createPipeInner$),
  },
];
