import { reverificationDenied$ } from "../auth/reverification";
import { sql } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { auditDetailsSql, auditEventSql } from "../services/audit-event-sql";
import { registerRemotePipe$ } from "../services/remote-pipes";
import {
  webTerminalEnabled$,
  nodeTrickleIceEnabled$,
} from "../services/remote-service-feature";
import type { RemoteService } from "@okouai/api-contracts/validators/remote-device-approval";
import { randomBytes, randomUUID } from "node:crypto";
import { sandboxNodeRoutes } from "./sandbox-node";
import { command } from "ccstate";
import {
  NODE_TUNNEL_CAPABILITY,
  NODE_DELEGATE_CAPABILITY,
  nodeTunnelContract,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, queryOf } from "../context/request";
import {
  createNodeWebRtcTokens,
  publishComputerUsePipeWake,
} from "../external/realtime";
import { relayCity } from "../../lib/relay-cities";
import { notFound } from "../../lib/error";
import {
  resolveBrowserNodeAccess$,
  resolveGrantedNodeAccess$,
  resolveRunThreadContext$,
} from "../services/computer-use.service";

import {
  NODE_TICKET_TTL_SECONDS,
  nodeTicketPublicKeys,
  signNodeTicket,
} from "../services/node-ticket";
import { createPipeGrant, pipeRelayUrl } from "../services/pipe-grant";
import type { RouteEntry } from "../route-entry";

/** Browser relay pipes match the directory-pipe lifetime. */
const BROWSER_PIPE_MAX_TTL_SECONDS = 15 * 60;
/** Services a browser session may use; exec and TCP stay CLI-only. */
function isBrowserService(service: NodeTunnelService): boolean {
  return (
    service === "svc:resources" ||
    service === "svc:meta" ||
    service === "svc:fs"
  );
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
      message:
        "Browser sessions can only use the resources, meta and fs services",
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
      readonly ownerId: string;
      readonly managed: boolean;
      readonly services: readonly RemoteService[];
      readonly webRtc: boolean;
      readonly trickle: boolean;
      readonly maxTtlSeconds: number | undefined;
      readonly accessDeadline: number | undefined;
      readonly browser: boolean;
      readonly terminal: boolean;
      readonly ownerSession?: boolean;
      /** The calling run, for agent tokens. */
      readonly runId: string | null;
    }
  | { readonly status: "denied"; readonly response: NodeAccessDenied };

type NodeAccessDenied =
  | typeof deviceAccessRequired
  | typeof hostOffline
  | typeof hostUnsupported
  | ReturnType<typeof notFound>;

const resolveNodeAccess$ = command(
  async (
    { get, set },
    connectionId: string,
    signal: AbortSignal,
    services: readonly RemoteService[] = [],
    purpose?: "terminal" | "delegate",
  ): Promise<NodeAccess> => {
    const auth = get(organizationAuthContext$);
    const terminal = purpose === "terminal";
    const requiredCapability =
      purpose === "delegate"
        ? NODE_DELEGATE_CAPABILITY
        : NODE_TUNNEL_CAPABILITY;
    if (
      auth.tokenType === "session" &&
      requiredCapability !== NODE_DELEGATE_CAPABILITY
    ) {
      const access = await set(
        resolveBrowserNodeAccess$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          targetHostId: connectionId,
          terminal,
          requiredCapability: NODE_TUNNEL_CAPABILITY,
          services: services.length ? services : ["fs"],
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
            ownerId: access.ownerId,
            managed: access.managed,
            services: services.length ? services : ["fs"],
            webRtc: access.webRtc,
            trickle: access.trickle,
            maxTtlSeconds: undefined,
            accessDeadline: undefined,
            browser: true,
            terminal,
            ownerSession: access.ownerSession,
            runId: null,
          };
        }
      }
    }

    if (auth.tokenType !== "agent" && auth.tokenType !== "session") {
      return { status: "denied", response: deviceAccessRequired };
    }
    const runId = auth.tokenType === "agent" ? auth.runId : null;
    const targetHostId = connectionId.toLowerCase();
    const access = await set(
      resolveGrantedNodeAccess$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        runId,
        terminal,
        services,
        targetHostId,
        requiredCapability,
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
          ...access,
          services,
          maxTtlSeconds: access.maxTtlSeconds,
          accessDeadline: access.accessDeadline,
          browser: false,
          runId,
          terminal,
        };
      }
    }
  },
);

const relayCityInner$ = command(({ get, set }, _signal: AbortSignal) => {
  const { colo, locale } = get(queryOf(nodeTunnelContract.relayCity));
  set(setResHeader$, "Cache-Control", "private, max-age=86400");
  return { status: 200 as const, body: { city: relayCity(colo, locale) } };
});

const keysInner$ = command(({ set }, _signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "public, max-age=300");
  return { status: 200 as const, body: { keys: nodeTicketPublicKeys() } };
});

const serviceForScope = Object.freeze({
  "svc:exec": "exec",
  "svc:fs": "fs",
  "svc:meta": "fs",
  "svc:resources": "resources",
  tcp: "forward",
} as const satisfies Record<NodeTunnelService, RemoteService>);

// A tunnel grant carries no target TCP port. Reserve a signed service mask
// so a ticket cannot be replayed on another member's or service's relay.
function managedPort(access: NodeAccess) {
  if (access.status !== "allowed" || !access.managed) {
    return undefined;
  }
  const mask = { exec: 1, fs: 2, forward: 4, desktop: 8, resources: 32 };
  return access.services.reduce(
    (port, service) => {
      return port | mask[service];
    },
    access.ownerSession ? 16 | 64 : 16,
  );
}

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
      body.data.services.map((scope) => {
        return serviceForScope[scope];
      }),
    );
    signal.throwIfAborted();
    if (access.status === "denied") {
      return access.response;
    }

    const runId = access.status === "allowed" ? access.runId : null;
    const thread =
      runId && !managedPort(access)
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
      managedPort: managedPort(access),
      ownerSession: access.ownerSession === true,
      maxTtlSeconds: access.maxTtlSeconds,
      accessDeadline: access.accessDeadline,
    });
    // Only a browser opening the resource monitor needs a wake with its ticket.
    const pipe =
      access.browser &&
      body.data.services.length === 1 &&
      body.data.services[0] === "svc:resources" &&
      get(queryOf(nodeTunnelContract.createTicket)).wake === "resources"
        ? await set(
            wakePipe$,
            access,
            {
              rtcSession: get(queryOf(nodeTunnelContract.createTicket))
                .rtcSession,
            },
            signal,
          )
        : undefined;
    signal.throwIfAborted();
    if (pipe && pipe.status !== 200) {
      return pipe;
    }
    return {
      status: 200 as const,
      body: {
        ...(pipe ? { grant: pipe.body } : {}),
        ticket,
        ticketExp,
        nodeId: access.hostId,
        localPort: null,
        ...(managedPort(access) ? { managed: true as const } : {}),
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

  const requested =
    body.data.services?.map((service) => {
      return serviceForScope[service];
    }) ?? [];
  if (
    get(organizationAuthContext$).tokenType !== "agent" &&
    body.data.services?.some((service) => {
      return !isBrowserService(service);
    })
  ) {
    return servicesNotAllowed;
  }
  const access = await set(
    resolveNodeAccess$,
    body.data.connectionId,
    signal,
    requested,
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  // The relay reaches the node over the network, which needs approval.
  if (access.managed && !access.services.length) {
    return deviceAccessRequired;
  }

  return set(
    wakePipe$,
    access,
    { rtcSession: get(queryOf(nodeTunnelContract.createPipe)).rtcSession },
    signal,
  );
});

const desktopBody$ = bodyResultOf(nodeTunnelContract.openDesktop);

const terminalBody$ = bodyResultOf(nodeTunnelContract.openTerminal);
function pairedService(terminal: boolean) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    if (terminal && !(await get(webTerminalEnabled$))) {
      return deviceAccessRequired;
    }
    const body = await get(terminal ? terminalBody$ : desktopBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const auth = get(organizationAuthContext$);
    // The API observes pairing issuance, not subsequent RTC or relay activity.
    const recordAccess = async (status: number) => {
      if (auth.tokenType !== "session") {
        return;
      }
      const event = auditEventSql({
        orgId: auth.orgId,
        userId: auth.userId,
        type: "remote_device",
        action: "connection.accessed",
        outcome:
          status === 200
            ? "success"
            : status === 403 || status === 404
              ? "denied"
              : "failure",
        deviceId: body.data.connectionId,
        connectionId: body.data.connectionId,
        connectionKind: "desktop",
        details: auditDetailsSql({
          operation: terminal ? "terminal" : "remote_desktop",
          status,
        }),
      });
      await set(writeDb$).execute(sql`SELECT ${event}`);
      signal.throwIfAborted();
    };
    if (auth.tokenType === "session") {
      const denied = await get(reverificationDenied$);
      signal.throwIfAborted();
      if (denied) {
        await recordAccess(denied.status);
        signal.throwIfAborted();
        return denied;
      }
    }
    const access = await set(
      resolveNodeAccess$,
      body.data.connectionId,
      signal,
      [terminal ? "exec" : "desktop"],
      terminal ? "terminal" : undefined,
    );
    signal.throwIfAborted();
    if (access.status === "denied") {
      await recordAccess(access.response.status);
      signal.throwIfAborted();
      return access.response;
    }

    const ticketId = randomUUID();
    const pairingKey = randomBytes(32).toString("base64url");
    const ticket = signNodeTicket({
      nodeId: access.hostId,
      orgId: auth.orgId,
      userId: auth.userId,
      scope: terminal ? ["svc:terminal"] : ["svc:screen"],
      managedPort: managedPort(access),
      ownerSession: access.ownerSession === true,
      ticketId,
      maxTtlSeconds: access.maxTtlSeconds,
      accessDeadline: access.accessDeadline,
    });
    const { rtcSession } = get(
      queryOf(
        terminal
          ? nodeTunnelContract.openTerminal
          : nodeTunnelContract.openDesktop,
      ),
    );
    const pipe = await set(
      wakePipe$,
      access,
      { desktop: { ticketId, pairingKey }, rtcSession },
      signal,
    );
    signal.throwIfAborted();
    await recordAccess(pipe.status);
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
          localPort: null,
        },
        grant: pipe.body,
        ...(terminal ? {} : { screen: "native" as const }),
        pairingKey,
      },
    };
  });
}
const openDesktopInner$ = pairedService(false);
const openTerminalInner$ = pairedService(true);
// Port 16 is the empty service mask, reserved for pipe-ID-bound delegations.
// Existing managed sessions always set at least one service bit.
const DELEGATED_PORT = 16;
const delegateBody$ = bodyResultOf(nodeTunnelContract.delegate);
const delegateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(delegateBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { connectionId, services } = body.data;
  const access = await set(
    resolveNodeAccess$,
    connectionId,
    signal,
    services.map((scope) => {
      return serviceForScope[scope];
    }),
    "delegate",
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  if (access.status !== "allowed") {
    return deviceAccessRequired;
  }
  const pipe = await set(wakePipe$, access, { delegated: true }, signal);
  signal.throwIfAborted();
  if (pipe.status !== 200) {
    return pipe;
  }
  const auth = get(organizationAuthContext$);
  return {
    status: 200 as const,
    body: signNodeTicket({
      nodeId: access.hostId,
      orgId: auth.orgId,
      userId: auth.userId,
      scope: services,
      delegation: pipe.body,
      accessDeadline: pipe.body.exp,
    }),
  };
});

function pipeLifetime(
  access: Extract<NodeAccess, { status: "allowed" }>,
  delegated: boolean,
) {
  const limit = delegated
    ? NODE_TICKET_TTL_SECONDS
    : access.browser
      ? BROWSER_PIPE_MAX_TTL_SECONDS
      : undefined;
  return limit === undefined
    ? access.maxTtlSeconds
    : Math.min(limit, access.maxTtlSeconds ?? limit);
}

function invalidGrant(
  access: Extract<NodeAccess, { status: "allowed" }>,
  fresh: NodeAccess,
  expiry: number,
) {
  return (
    fresh.status !== "allowed" ||
    fresh.managed !== access.managed ||
    fresh.ownerId !== access.ownerId ||
    managedPort(fresh) !== managedPort(access) ||
    fresh.connectionGeneration !== access.connectionGeneration ||
    (fresh.accessDeadline !== undefined && expiry > fresh.accessDeadline)
  );
}

function supportsTrickle(
  access: Extract<NodeAccess, { status: "allowed" }>,
  delegated?: boolean,
) {
  return access.browser && access.webRtc && access.trickle && !delegated;
}

const wakePipe$ = command(
  async (
    { get, set },
    access: Extract<NodeAccess, { status: "allowed" }>,
    {
      desktop,
      delegated,
      rtcSession,
    }: {
      desktop?: { ticketId: string; pairingKey: string };
      delegated?: boolean;
      rtcSession?: string;
    },
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const grant = createPipeGrant({
      managedPort: delegated ? DELEGATED_PORT : managedPort(access),
      orgId: auth.orgId,
      userId: auth.userId,
      maxTtlSeconds: pipeLifetime(access, delegated === true),
    });
    if (access.managed || delegated) {
      await set(
        registerRemotePipe$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          ownerId: access.ownerId,
          connectionId: access.hostId,
          pipeId: grant.pipeId,
          // Owner pipes are still tracked for unbinding and membership changes.
          // Agent service revocations only match pipes carrying grant names.
          services: access.browser ? [] : [...new Set(access.services)],
          expiresAt: new Date(grant.exp * 1000),
        },
        signal,
      );
      const fresh = await set(
        resolveNodeAccess$,
        access.hostId,
        signal,
        access.services,
        access.terminal ? "terminal" : delegated ? "delegate" : undefined,
      );
      signal.throwIfAborted();
      if (invalidGrant(access, fresh, grant.exp)) {
        return deviceAccessRequired;
      }
    }
    const realtime =
      rtcSession &&
      supportsTrickle(access, delegated) &&
      (await get(nodeTrickleIceEnabled$))
        ? {
            hostId: access.hostId,
            generation: access.connectionGeneration,
            orgId: auth.orgId,
            userId: auth.userId,
            session: rtcSession,
          }
        : undefined;
    signal.throwIfAborted();
    const rtc = access.webRtc
      ? await createNodeWebRtcTokens(grant.pipeId, grant.exp, realtime)
      : undefined;
    signal.throwIfAborted();
    const relayUrl = pipeRelayUrl();
    const published = await publishComputerUsePipeWake(
      {
        userId: access.ownerId,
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
        ...(rtc ? { webRtcToken: rtc.host, rtcChannels: rtc.rtcChannels } : {}),
        ...(desktop ? { desktop } : {}),
        mode: "tunnel",
        relayUrl,
      },
    );
    signal.throwIfAborted();
    if ((desktop || delegated) && !published) {
      return {
        status: 503 as const,
        body: {
          error: {
            code: access.terminal
              ? "TERMINAL_WAKE_FAILED"
              : "DESKTOP_WAKE_FAILED",
            message: "Could not notify the node",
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
        ...(rtc
          ? { webRtcToken: rtc.client, rtcChannels: rtc.rtcChannels }
          : {}),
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
  {
    route: nodeTunnelContract.delegate,
    handler: authRoute(nodeTunnelAuth, delegateInner$),
  },
  { route: nodeTunnelContract.keys, handler: keysInner$ },
  {
    route: nodeTunnelContract.relayCity,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session"],
      },
      relayCityInner$,
    ),
  },
  {
    route: nodeTunnelContract.createTicket,
    handler: authRoute(nodeTunnelAuth, createTicketInner$),
  },
  {
    route: nodeTunnelContract.openTerminal,
    handler: authRoute(nodeTunnelAuth, openTerminalInner$),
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
