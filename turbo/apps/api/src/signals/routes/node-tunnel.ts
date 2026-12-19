import type { LoopbackChallenge } from "@okouai/api-contracts/validators/computer-use";
import type { NodeAccessVersion } from "../services/node-access-versions";
import { issueStreamPairing$ } from "../services/node-stream-pairing";
import { checkReverification$ } from "../auth/reverification";
import { and, eq, isNull, sql } from "drizzle-orm";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { db$, writeDb$ } from "../external/db";
import { auditDetailsSql, auditEventSql } from "../services/audit-event-sql";
import { registerRemotePipe$ } from "../services/remote-pipes";
import type { RemoteService } from "@okouai/api-contracts/validators/remote-device-approval";
import { randomBytes, randomUUID } from "node:crypto";
import { sandboxNodeRoutes } from "./sandbox-node";
import { command } from "ccstate";
import {
  NODE_TUNNEL_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
  NODE_DELEGATE_CAPABILITY,
  nodeTunnelContract,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import type { ComputerUseIrohTransport } from "@okouai/db/jsonb-contracts/computer-use-host";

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
  isTunnelV3Enabled,
  verifyEd25519Hex,
  resolveIrohRelaySession$,
} from "../services/iroh-transport";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";

import {
  NODE_TICKET_TTL_SECONDS,
  nodeTicketPublicKeys,
  signNodeTicket,
} from "../services/node-ticket";
import {
  createPipeGrant,
  pipeRelayUrl,
  nodeRequest,
  nodeSignalUrl,
} from "../services/pipe-grant";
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
      readonly accessVersion?: NodeAccessVersion;
      readonly services: readonly RemoteService[];
      readonly webRtc: boolean;
      readonly rendezvous: boolean;
      readonly trickle: boolean;
      readonly v3Presence: boolean;
      readonly irohTransport: ComputerUseIrohTransport | null;
      readonly maxTtlSeconds: number | undefined;
      readonly accessDeadline: number | undefined;
      readonly serviceSessions: boolean;
      readonly service?: "control" | "network";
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

function selectedService(
  purpose?: "terminal" | "delegate" | "control" | "network",
) {
  return purpose === "control" || purpose === "network" ? purpose : undefined;
}

const resolveNodeAccess$ = command(
  async (
    { get, set },
    connectionId: string,
    signal: AbortSignal,
    services: readonly RemoteService[],
    options: {
      purpose?: "terminal" | "delegate" | "control" | "network" | undefined;
      v3Presence?: boolean;
    } = {},
  ): Promise<NodeAccess> => {
    const auth = get(organizationAuthContext$);
    const { purpose } = options;
    const v3Presence = options.v3Presence === true;
    const terminal = purpose === "terminal";
    const service = selectedService(purpose);
    const transportCapability = v3Presence
      ? NODE_TUNNEL_V3_CAPABILITY
      : NODE_TUNNEL_CAPABILITY;
    const requiredCapability =
      purpose === "delegate" ? NODE_DELEGATE_CAPABILITY : transportCapability;
    const isBrowserSession =
      auth.tokenType === "session" &&
      requiredCapability !== NODE_DELEGATE_CAPABILITY;
    if (
      !isBrowserSession &&
      auth.tokenType !== "agent" &&
      auth.tokenType !== "session"
    ) {
      return { status: "denied", response: deviceAccessRequired };
    }
    const effectiveServices =
      isBrowserSession && services.length === 0 ? (["fs"] as const) : services;
    const runId =
      !isBrowserSession && auth.tokenType === "agent" ? auth.runId : null;
    const access = isBrowserSession
      ? await set(
          resolveBrowserNodeAccess$,
          {
            orgId: auth.orgId,
            userId: auth.userId,
            targetHostId: connectionId,
            terminal,
            requiredCapability: transportCapability,
            services: effectiveServices,
            v3Presence,
          },
          signal,
        )
      : await set(
          resolveGrantedNodeAccess$,
          {
            orgId: auth.orgId,
            userId: auth.userId,
            runId,
            service,
            terminal,
            services: effectiveServices,
            v3Presence,
            targetHostId: connectionId.toLowerCase(),
            requiredCapability,
          },
          signal,
        );
    signal.throwIfAborted();
    if (access.status === "not_found") {
      return {
        status: "denied",
        response: notFound("Remote Device connection not found"),
      };
    }
    if (access.status === "not_authorized") {
      return { status: "denied", response: deviceAccessRequired };
    }
    if (access.status === "host_offline") {
      return { status: "denied", response: hostOffline };
    }
    if (access.status === "host_unsupported") {
      return { status: "denied", response: hostUnsupported };
    }
    return {
      status: "allowed",
      hostId: access.hostId,
      connectionGeneration: access.connectionGeneration,
      ownerId: access.ownerId,
      managed: access.managed,
      accessVersion: access.accessVersion,
      services: effectiveServices,
      webRtc: access.webRtc,
      rendezvous: access.rendezvous,
      trickle: access.trickle,
      v3Presence: access.v3Presence,
      irohTransport: access.irohTransport,
      maxTtlSeconds:
        "maxTtlSeconds" in access ? access.maxTtlSeconds : undefined,
      accessDeadline:
        "accessDeadline" in access ? access.accessDeadline : undefined,
      serviceSessions: access.serviceSessions,
      service,
      browser: isBrowserSession,
      terminal,
      ownerSession: "ownerSession" in access ? access.ownerSession : undefined,
      runId,
    };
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

function mapNodeTunnelServices(
  services: readonly NodeTunnelService[] | undefined,
): RemoteService[] {
  return (
    services?.map((service) => {
      return serviceForScope[service];
    }) ?? []
  );
}

function hasDisallowedBrowserServices(
  tokenType: string,
  services: readonly NodeTunnelService[] | undefined,
): boolean {
  return (
    tokenType !== "agent" &&
    (services?.some((service) => {
      return !isBrowserService(service);
    }) ??
      false)
  );
}

function matchesService(
  operations: readonly NodeTunnelService[] | undefined,
  service: "control" | "network" | undefined,
) {
  if (!service) {
    return true;
  }
  return (
    operations?.length &&
    operations.every((op) => {
      return (op === "tcp") === (service === "network");
    })
  );
}

function canBundleWake(
  services: readonly NodeTunnelService[],
  control: boolean,
) {
  return control || (services.length === 1 && services[0] === "svc:resources");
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
    const query = get(queryOf(nodeTunnelContract.createTicket));
    const service = query.service;
    if (!matchesService(body.data.services, service)) {
      return deviceAccessRequired;
    }
    if (hasDisallowedBrowserServices(auth.tokenType, body.data.services)) {
      return servicesNotAllowed;
    }

    const access = await set(
      resolveNodeAccess$,
      body.data.connectionId,
      signal,
      mapNodeTunnelServices(body.data.services),
      { purpose: service },
    );
    signal.throwIfAborted();
    if (access.status === "denied") {
      return access.response;
    }

    if (service && !access.serviceSessions) {
      return hostUnsupported;
    }
    const port = managedPort(access);
    const thread =
      access.runId && !port
        ? await set(
            resolveRunThreadContext$,
            { orgId: auth.orgId, userId: auth.userId, runId: access.runId },
            signal,
          )
        : null;
    signal.throwIfAborted();
    const { ticket, ticketExp } = signNodeTicket({
      nodeId: access.hostId,
      orgId: auth.orgId,
      userId: auth.userId,
      scope: body.data.services,
      service,
      managedPort: port,
      ownerSession: access.ownerSession === true,
      maxTtlSeconds: access.maxTtlSeconds,
      accessDeadline: access.accessDeadline,
    });

    const pipe =
      access.browser &&
      canBundleWake(body.data.services, access.service === "control") &&
      query.wake === "resources"
        ? await set(
            wakePipe$,
            access,
            { rtcSession: query.rtcSession, rtcSocket: query.rtcSocket },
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
        ...(service ? { service } : {}),
        ...(pipe ? { grant: pipe.body } : {}),
        ticket,
        ticketExp,
        nodeId: access.hostId,
        localPort: null,
        ...(port ? { managed: true as const } : {}),
        ...(thread ? { threadId: thread.threadId } : {}),
        ...(thread?.threadTitle ? { threadTitle: thread.threadTitle } : {}),
      },
    };
  },
);

const createPipeBody$ = bodyResultOf(nodeTunnelContract.createPipe);

const connectV3Body$ = bodyResultOf(nodeTunnelContract.connectV3);

function v3HostUnsupported() {
  return {
    status: 409 as const,
    body: {
      error: {
        code: "HOST_UNSUPPORTED",
        message: `This computer does not advertise ${NODE_TUNNEL_V3_CAPABILITY}.`,
      },
    },
  };
}

function v3IrohTransportUnavailable() {
  return {
    status: 503 as const,
    body: {
      error: {
        code: "IROH_TRANSPORT_UNAVAILABLE",
        message: `This computer advertises ${NODE_TUNNEL_V3_CAPABILITY}, but its verified iroh transport registration is unavailable.`,
      },
    },
  };
}

function v3IrohRelayUnavailable() {
  return {
    status: 503 as const,
    body: {
      error: {
        code: "IROH_RELAY_UNAVAILABLE",
        message:
          "Unable to resolve Okou iroh relays or issue a relay auth token.",
      },
    },
  };
}

// A listening port proves nothing. Verify the browser challenge against the
// user's registered node before releasing any credential to the local socket.
const authorizeLoopback$ = command(
  async (
    { get },
    bridge: LoopbackChallenge | undefined,
    relayUrls: readonly string[],
    directAddrs: readonly string[],
    signal: AbortSignal,
  ) => {
    if (!bridge) {
      return { ticket: {}, response: {} };
    }
    const auth = get(organizationAuthContext$);
    if (
      auth.tokenType !== "session" ||
      get(queryOf(nodeTunnelContract.connectV3)).service !== "control"
    ) {
      return null;
    }
    const [local] = await get(db$)
      .select({ transport: computerUseHosts.irohTransport })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.id, bridge.hostId),
          eq(computerUseHosts.orgId, auth.orgId),
          eq(computerUseHosts.userId, auth.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      );
    signal.throwIfAborted();
    if (
      !local?.transport ||
      !verifyEd25519Hex(
        local.transport.endpointId,
        `okou-loopback-v3\n${bridge.hostId}\n${bridge.challenge}\n${bridge.nonce}`,
        bridge.signature,
      )
    ) {
      return null;
    }
    return {
      ticket: { bridge: { nonce: bridge.nonce, relayUrls, directAddrs } },
      response: { bridgeNonce: bridge.nonce },
    };
  },
);

const connectV3Inner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(connectV3Body$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }

  const auth = get(organizationAuthContext$);
  const featureFlags = await set(
    loadUserFeatureSwitchContext$,
    auth.orgId,
    auth.userId,
    signal,
  );
  signal.throwIfAborted();
  if (!isTunnelV3Enabled(featureFlags)) {
    return v3HostUnsupported();
  }
  const { service } = get(queryOf(nodeTunnelContract.connectV3));
  if (!matchesService(body.data.services, service)) {
    return deviceAccessRequired;
  }
  if (hasDisallowedBrowserServices(auth.tokenType, body.data.services)) {
    return servicesNotAllowed;
  }

  const access = await set(
    resolveNodeAccess$,
    body.data.connectionId,
    signal,
    mapNodeTunnelServices(body.data.services),
    { purpose: service, v3Presence: true },
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  if (service && !access.serviceSessions) {
    return hostUnsupported;
  }
  if (!access.v3Presence) {
    return v3HostUnsupported();
  }
  if (!access.irohTransport?.endpointId) {
    return v3IrohTransportUnavailable();
  }

  const targetEndpointId = access.irohTransport.endpointId;
  const relaySession = await set(
    resolveIrohRelaySession$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      targetRelayUrls: access.irohTransport.relayUrls,
    },
    signal,
  );
  signal.throwIfAborted();
  if (!relaySession) {
    return v3IrohRelayUnavailable();
  }
  const { relayUrls, relayToken } = relaySession;
  const directAddrs = [...access.irohTransport.directAddrs];
  const local = await set(
    authorizeLoopback$,
    body.data.bridge,
    relayUrls,
    directAddrs,
    signal,
  );
  if (!local) {
    return deviceAccessRequired;
  }
  const managed = access.managed === true;
  const thread =
    access.runId && !managed
      ? await set(
          resolveRunThreadContext$,
          { orgId: auth.orgId, userId: auth.userId, runId: access.runId },
          signal,
        )
      : null;
  signal.throwIfAborted();

  // Tunnel v3 binds tickets to the target iroh Ed25519 EndpointId (`eid`) rather
  // than a legacy V2 relay port, so omit `managedPort` (`link: relay:...`).
  const { ticket, ticketExp } = signNodeTicket({
    nodeId: access.hostId,
    orgId: auth.orgId,
    userId: auth.userId,
    scope: body.data.services,
    service,
    ownerSession: access.ownerSession === true,
    maxTtlSeconds: access.maxTtlSeconds,
    accessDeadline: access.accessDeadline,
    accessVersion: access.accessVersion,
    endpointId: targetEndpointId,
    ...local.ticket,
  });

  return {
    status: 200 as const,
    body: {
      ...(service ? { service } : {}),
      ticket,
      ticketExp,
      ...local.response,
      target: {
        nodeId: access.hostId,
        endpointId: targetEndpointId,
        relayUrls: [...relayUrls],
        relayToken,
        directAddrs,
      },
      ...(managed ? { managed: true as const } : {}),
      ...(thread ? { threadId: thread.threadId } : {}),
      ...(thread?.threadTitle ? { threadTitle: thread.threadTitle } : {}),
    },
  };
});

const createPipeInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(createPipeBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }

  if (
    hasDisallowedBrowserServices(
      get(organizationAuthContext$).tokenType,
      body.data.services,
    )
  ) {
    return servicesNotAllowed;
  }
  const { rtcSession, rtcSocket, service } = get(
    queryOf(nodeTunnelContract.createPipe),
  );
  if (!matchesService(body.data.services, service)) {
    return deviceAccessRequired;
  }
  const access = await set(
    resolveNodeAccess$,
    body.data.connectionId,
    signal,
    mapNodeTunnelServices(body.data.services),
    { purpose: service },
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  // The relay reaches the node over the network, which needs approval.
  if (access.managed && !access.services.length) {
    return deviceAccessRequired;
  }

  if (service && !access.serviceSessions) {
    return hostUnsupported;
  }
  return set(wakePipe$, access, { rtcSession, rtcSocket }, signal);
});

const desktopBody$ = bodyResultOf(nodeTunnelContract.openDesktop);

const authorizeInteractive$ = command(
  async (
    { get, set },
    connectionId: string,
    terminal: boolean,
    signal: AbortSignal,
    v3Presence?: boolean,
  ) => {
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
        deviceId: connectionId,
        connectionId: connectionId,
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
      const denied = await set(
        checkReverification$,
        terminal ? "terminal" : "remoteDesktop",
      );
      signal.throwIfAborted();
      if (denied) {
        await recordAccess(denied.status);
        signal.throwIfAborted();
        return { error: denied };
      }
    }
    const access = await set(
      resolveNodeAccess$,
      connectionId,
      signal,
      [terminal ? "exec" : "desktop"],
      {
        purpose: terminal ? "terminal" : undefined,
        v3Presence: v3Presence === true,
      },
    );
    signal.throwIfAborted();
    if (access.status === "denied") {
      await recordAccess(access.response.status);
      signal.throwIfAborted();
      return { error: access.response };
    }

    return { access, auth, recordAccess };
  },
);
const pairBody$ = bodyResultOf(nodeTunnelContract.pairStream);
const pairStream$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(pairBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const terminal = body.data.operation === "terminal";
  const caller = get(organizationAuthContext$);
  const v3 = isTunnelV3Enabled(
    await set(
      loadUserFeatureSwitchContext$,
      caller.orgId,
      caller.userId,
      signal,
    ),
  );
  signal.throwIfAborted();
  // Pair only on the transport that opened this Control session.
  if (v3 !== (body.data.transport === "iroh")) {
    return {
      status: 409 as const,
      body: {
        error: {
          code: "TRANSPORT_MISMATCH",
          message: "The selected transport changed. Open a new session.",
        },
      },
    };
  }
  const result = await set(
    authorizeInteractive$,
    body.data.connectionId,
    terminal,
    signal,
    v3,
  );
  signal.throwIfAborted();
  if (result.error) {
    return result.error;
  }
  const { auth, access, recordAccess } = result;
  if (!access.serviceSessions || !access.ownerSession) {
    return hostUnsupported;
  }
  const pairId = randomUUID();
  const target = terminal ? "svc:terminal" : "svc:screen";
  const ticketId = `${auth.orgId}:${auth.userId}:owner/${body.data.sessionId}/${target}/${pairId}`;
  if (v3) {
    if (!access.v3Presence) {
      return v3HostUnsupported();
    }
    const pairingKey = await set(issueStreamPairing$, access, ticketId, signal);
    await recordAccess(200);
    signal.throwIfAborted();
    return { status: 200 as const, body: { pairId, pairingKey } };
  }
  const pairingKey = randomBytes(32).toString("base64url");
  // Only the authenticated host receives the secret. Bind each one-shot
  // pairing to the user, live session, operation and request.
  const published = await nodeRequest(
    {
      hostId: access.hostId,
      connectionGeneration: access.connectionGeneration,
    },
    signal,
    {
      name: "pairStream",
      data: {
        ticketId,
        pairingKey,
      },
    },
  );
  signal.throwIfAborted();
  await recordAccess(published ? 200 : 503);
  signal.throwIfAborted();
  if (!published) {
    return {
      status: 503 as const,
      body: {
        error: { code: "PAIRING_FAILED", message: "Could not notify the node" },
      },
    };
  }
  return { status: 200 as const, body: { pairId, pairingKey } };
});
const terminalBody$ = bodyResultOf(nodeTunnelContract.openTerminal);
function pairedService(terminal: boolean) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const body = await get(terminal ? terminalBody$ : desktopBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(
      authorizeInteractive$,
      body.data.connectionId,
      terminal,
      signal,
    );
    signal.throwIfAborted();
    if (result.error) {
      return result.error;
    }
    const { auth, access, recordAccess } = result;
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
    const { rtcSession, rtcSocket } = get(
      queryOf(
        terminal
          ? nodeTunnelContract.openTerminal
          : nodeTunnelContract.openDesktop,
      ),
    );
    const pipe = await set(
      wakePipe$,
      access,
      { desktop: { ticketId, pairingKey }, rtcSession, rtcSocket },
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
    mapNodeTunnelServices(services),
    { purpose: "delegate" },
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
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

// Remove legacy Ably and old viewer negotiation once the replacement
// clients are live, enforced floors exclude older builds and old hosts drain.
async function signaling(
  access: Extract<NodeAccess, { status: "allowed" }>,
  grant: ReturnType<typeof createPipeGrant>,
  auth: { orgId: string; userId: string },
  {
    enabled,
    socket,
    session,
  }: { enabled: boolean; socket?: string; session?: string },
) {
  const host = {
    hostId: access.hostId,
    connectionGeneration: access.connectionGeneration,
  };
  if (enabled && access.rendezvous && socket) {
    // Older viewers expect a waiting relay. A grouped browser requests
    // a fresh relay wake only if the prepared offer fails.
    return {
      directSocket: nodeSignalUrl(host, grant.pipeId, grant.exp),
      directOnly:
        access.service === "control" ? { directOnly: true as const } : {},
    };
  }
  if (enabled && !access.rendezvous && session) {
    return {
      rtc: await createNodeWebRtcTokens(grant.pipeId, grant.exp, {
        hostId: access.hostId,
        generation: access.connectionGeneration,
        orgId: auth.orgId,
        userId: auth.userId,
        session,
      }),
    };
  }
  return {};
}

const wakePipe$ = command(
  async (
    { get, set },
    access: Extract<NodeAccess, { status: "allowed" }>,
    {
      desktop,
      delegated,
      rtcSocket,
      rtcSession,
    }: {
      desktop?: { ticketId: string; pairingKey: string };
      delegated?: boolean;
      rtcSocket?: "1";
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
          services: access.browser
            ? []
            : access.service === "control"
              ? ["exec", "fs", "desktop", "resources"]
              : [...new Set(access.services)],
          expiresAt: new Date(grant.exp * 1000),
        },
        signal,
      );
      const fresh = await set(
        resolveNodeAccess$,
        access.hostId,
        signal,
        access.services,
        {
          purpose: access.terminal
            ? "terminal"
            : delegated
              ? "delegate"
              : access.service,
        },
      );
      signal.throwIfAborted();
      if (invalidGrant(access, fresh, grant.exp)) {
        return deviceAccessRequired;
      }
    }
    const target = {
      hostId: access.hostId,
      connectionGeneration: access.connectionGeneration,
    };
    signal.throwIfAborted();
    const { directSocket, rtc, directOnly } = await signaling(
      access,
      grant,
      auth,
      {
        enabled: supportsTrickle(access, delegated),
        socket: rtcSocket,
        session: rtcSession,
      },
    );
    signal.throwIfAborted();
    const relayUrl = pipeRelayUrl();
    const wake = {
      pipeId: grant.pipeId,
      sub: grant.sub,
      port: grant.port,
      exp: grant.exp,
      hostSig: grant.hostSig,
      ...(rtc ? { webRtcToken: rtc.host, rtcChannels: rtc.rtcChannels } : {}),
      ...(desktop ? { desktop } : {}),
      mode: "tunnel" as const,
      relayUrl,
    };
    const published = access.rendezvous
      ? await nodeRequest(target, signal, {
          name: "pipeWake",
          data: { ...wake, ...directOnly, direct: !!directSocket },
        })
      : await publishComputerUsePipeWake(
          { ...target, userId: access.ownerId, orgId: auth.orgId },
          wake,
        );
    signal.throwIfAborted();
    if ((access.rendezvous || desktop || delegated) && !published) {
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
        ...directOnly,
        ...(directSocket ? { rtcSocket: directSocket } : {}),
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

const sessionTunnelAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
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
    handler: authRoute(sessionTunnelAuth, relayCityInner$),
  },
  {
    route: nodeTunnelContract.createTicket,
    handler: authRoute(nodeTunnelAuth, createTicketInner$),
  },
  {
    route: nodeTunnelContract.pairStream,
    handler: authRoute(sessionTunnelAuth, pairStream$),
  },
  {
    route: nodeTunnelContract.openTerminal,
    handler: authRoute(nodeTunnelAuth, openTerminalInner$),
  },
  {
    route: nodeTunnelContract.openDesktop,
    handler: authRoute(sessionTunnelAuth, openDesktopInner$),
  },
  {
    route: nodeTunnelContract.createPipe,
    handler: authRoute(nodeTunnelAuth, createPipeInner$),
  },
  {
    route: nodeTunnelContract.connectV3,
    handler: authRoute(nodeTunnelAuth, connectV3Inner$),
  },
];
