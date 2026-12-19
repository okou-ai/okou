import type { NodeAccessVersion } from "../services/node-access-versions";
import { issueStreamPairing$ } from "../services/node-stream-pairing";
import { checkReverification$ } from "../auth/reverification";
import { and, eq, isNull, sql } from "drizzle-orm";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { db$, writeDb$ } from "../external/db";
import { auditDetailsSql, auditEventSql } from "../services/audit-event-sql";
import type { RemoteService } from "@okouai/api-contracts/validators/remote-device-approval";
import { randomUUID } from "node:crypto";
import { sandboxNodeRoutes } from "./sandbox-node";
import { command, computed } from "ccstate";
import {
  NODE_TUNNEL_V3_CAPABILITY,
  nodeTunnelContract,
  type NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import type { ComputerUseIrohTransport } from "@okouai/db/jsonb-contracts/computer-use-host";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, queryOf } from "../context/request";
import { notFound } from "../../lib/error";
import {
  resolveBrowserNodeAccess$,
  resolveGrantedNodeAccess$,
  resolveRunThreadContext$,
} from "../services/computer-use.service";
import {
  verifyEd25519Hex,
  resolveIrohRelaySession$,
} from "../services/iroh-transport";

import {
  nodeTicketPublicKeys,
  signNodeTicket,
  signStreamGrant,
} from "../services/node-ticket";
import type { RouteEntry } from "../route-entry";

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
      readonly irohTransport: ComputerUseIrohTransport | null;
      readonly maxTtlSeconds: number | undefined;
      readonly accessDeadline: number | undefined;
      readonly serviceSessions: boolean;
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

function selectedService(purpose?: "terminal" | "control" | "network") {
  return purpose === "control" || purpose === "network" ? purpose : undefined;
}

const resolveNodeAccess$ = command(
  async (
    { get, set },
    connectionId: string,
    signal: AbortSignal,
    services: readonly RemoteService[],
    options: {
      purpose?: "terminal" | "control" | "network" | undefined;
    } = {},
  ): Promise<NodeAccess> => {
    const auth = get(organizationAuthContext$);
    const { purpose } = options;
    const terminal = purpose === "terminal";
    const service = selectedService(purpose);
    const isBrowserSession = auth.tokenType === "session";
    if (!isBrowserSession && auth.tokenType !== "agent") {
      return { status: "denied", response: deviceAccessRequired };
    }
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
            services,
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
            services,
            targetHostId: connectionId.toLowerCase(),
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
      irohTransport: access.irohTransport,
      maxTtlSeconds:
        "maxTtlSeconds" in access ? access.maxTtlSeconds : undefined,
      accessDeadline:
        "accessDeadline" in access ? access.accessDeadline : undefined,
      serviceSessions: access.serviceSessions,
      ownerSession: "ownerSession" in access ? access.ownerSession : undefined,
      runId,
    };
  },
);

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

function mapNodeTunnelServices(
  services: readonly NodeTunnelService[],
): RemoteService[] {
  return services.map((service) => {
    return serviceForScope[service];
  });
}

function hasDisallowedBrowserServices(
  tokenType: string,
  services: readonly NodeTunnelService[],
): boolean {
  return (
    tokenType !== "agent" &&
    services.some((service) => {
      return !isBrowserService(service);
    })
  );
}

function matchesService(
  operations: readonly NodeTunnelService[],
  service: "control" | "network",
) {
  return operations.every((op) => {
    return (op === "tcp") === (service === "network");
  });
}

const connectV3Body$ = bodyResultOf(nodeTunnelContract.connectV3);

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
const verifiedBridgeNonce$ = computed(async (get) => {
  const body = await get(connectV3Body$);
  if (!body.ok || !body.data.bridge) {
    return undefined;
  }
  const { bridge } = body.data;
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
  if (!local?.transport) {
    return null;
  }
  const valid = verifyEd25519Hex(
    local.transport.endpointId,
    `okou-loopback-v3\n${bridge.hostId}\n${bridge.challenge}\n${bridge.nonce}`,
    bridge.signature,
  );
  return valid ? bridge.nonce : null;
});

// An established connection already has a path. Only new dials need routes.
const deviceRoutes$ = command(
  async (
    { get, set },
    transport: ComputerUseIrohTransport,
    bridgeNonce: string | undefined,
    signal: AbortSignal,
  ) => {
    const { renewEndpoint } = get(queryOf(nodeTunnelContract.connectV3));
    if (renewEndpoint) {
      if (renewEndpoint !== transport.endpointId || bridgeNonce) {
        return deviceAccessRequired;
      }
      return { relayUrls: [], directAddrs: [] };
    }
    const { userId, orgId, tokenType } = get(organizationAuthContext$);
    const relay = await set(
      resolveIrohRelaySession$,
      { userId, orgId, targetRelayUrls: transport.relayUrls },
      signal,
    );
    signal.throwIfAborted();
    const directAddrs = [...transport.directAddrs];
    const native = tokenType === "agent" || bridgeNonce !== undefined;
    if (!relay && (!native || directAddrs.length === 0)) {
      return v3IrohRelayUnavailable();
    }
    return {
      relayUrls: [...(relay?.relayUrls ?? [])],
      relayToken: relay?.relayToken,
      directAddrs,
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
  const { service, renewEndpoint } = get(queryOf(nodeTunnelContract.connectV3));
  if (!matchesService(body.data.services, service)) {
    return deviceAccessRequired;
  }
  if (hasDisallowedBrowserServices(auth.tokenType, body.data.services)) {
    return servicesNotAllowed;
  }

  const bridgeNonce = await get(verifiedBridgeNonce$);
  signal.throwIfAborted();
  if (bridgeNonce === null) {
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
  if (!access.serviceSessions) {
    return hostUnsupported;
  }
  if (!access.irohTransport?.endpointId) {
    return v3IrohTransportUnavailable();
  }

  const targetEndpointId = access.irohTransport.endpointId;
  const routes = await set(
    deviceRoutes$,
    access.irohTransport,
    bridgeNonce,
    signal,
  );
  signal.throwIfAborted();
  if ("status" in routes) {
    return routes;
  }
  const managed = access.managed === true;
  const thread =
    access.runId && !managed && !renewEndpoint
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
    ownerSession: access.ownerSession === true,
    maxTtlSeconds: access.maxTtlSeconds,
    accessDeadline: access.accessDeadline,
    accessVersion: access.accessVersion,
    endpointId: targetEndpointId,
    bridge: bridgeNonce
      ? {
          nonce: bridgeNonce,
          relayUrls: routes.relayUrls,
          directAddrs: routes.directAddrs,
        }
      : undefined,
  });

  return {
    status: 200 as const,
    body: {
      service,
      ticket,
      ticketExp,
      bridgeNonce,
      target: {
        nodeId: access.hostId,
        endpointId: targetEndpointId,
        ...routes,
      },
      ...(managed ? { managed: true as const } : {}),
      ...(thread ? { threadId: thread.threadId } : {}),
      ...(thread?.threadTitle ? { threadTitle: thread.threadTitle } : {}),
    },
  };
});

const authorizeInteractive$ = command(
  async (
    { get, set },
    connectionId: string,
    terminal: boolean,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    // Audit each interactive grant at issuance.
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
      },
    );
    signal.throwIfAborted();
    if (access.status === "denied") {
      await recordAccess(access.response.status);
      signal.throwIfAborted();
      return { error: access.response };
    }

    if (!access.serviceSessions || !access.ownerSession) {
      await recordAccess(409);
      signal.throwIfAborted();
      return { error: hostUnsupported };
    }
    return { access, auth, recordAccess };
  },
);
const authorizeStreamBody$ = bodyResultOf(nodeTunnelContract.authorizeStream);
const authorizeStream$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(authorizeStreamBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { connectionId, operation, sessionId } = body.data;
  const result = await set(
    authorizeInteractive$,
    connectionId,
    operation === "terminal",
    signal,
  );
  signal.throwIfAborted();
  if (result.error) {
    return result.error;
  }
  const { auth, access, recordAccess } = result;
  if (!access.irohTransport || !access.accessVersion) {
    await recordAccess(409);
    signal.throwIfAborted();
    return hostUnsupported;
  }
  const grant = signStreamGrant({
    nodeId: access.hostId,
    orgId: auth.orgId,
    userId: auth.userId,
    endpointId: access.irohTransport.endpointId,
    accessVersion: access.accessVersion,
    sessionId,
    operation,
  });
  await recordAccess(200);
  signal.throwIfAborted();
  return { status: 200 as const, body: grant };
});

// Installed V3 hosts without stream grants require the paired record protocol.
const pairBody$ = bodyResultOf(nodeTunnelContract.pairStream);
const pairStream$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(pairBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const terminal = body.data.operation === "terminal";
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
  const pairId = randomUUID();
  const target = terminal ? "svc:terminal" : "svc:screen";
  const ticketId = `${auth.orgId}:${auth.userId}:owner/${body.data.sessionId}/${target}/${pairId}`;
  const pairingKey = await set(issueStreamPairing$, access, ticketId, signal);
  await recordAccess(200);
  signal.throwIfAborted();
  return { status: 200 as const, body: { pairId, pairingKey } };
});
// The shell capability applies only to agent tokens.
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
  { route: nodeTunnelContract.keys, handler: keysInner$ },
  {
    route: nodeTunnelContract.authorizeStream,
    handler: authRoute(sessionTunnelAuth, authorizeStream$),
  },
  {
    route: nodeTunnelContract.pairStream,
    handler: authRoute(sessionTunnelAuth, pairStream$),
  },
  {
    route: nodeTunnelContract.connectV3,
    handler: authRoute(nodeTunnelAuth, connectV3Inner$),
  },
];
