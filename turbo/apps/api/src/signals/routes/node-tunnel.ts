import type { NodeAccessVersion } from "../services/node-access-versions";
import { checkReverification$ } from "../auth/reverification";
import { and, eq, isNull, ne, sql } from "drizzle-orm";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { db$, writeDb$ } from "../external/db";
import { auditDetailsSql, auditEventSql } from "../services/audit-event-sql";
import type { ComputerUseHostKind } from "@okouai/api-contracts/contracts/computer-use";
import type {
  ComputerService,
  RemoteService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { union } from "zod";
import { threadNodeRoutes, connectThreadNode$ } from "./thread-node";
import { command, computed } from "ccstate";
import {
  NODE_TUNNEL_V3_CAPABILITY,
  nodeTunnelContract,
  threadNodeContract,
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
    service === "svc:chrome-profiles" ||
    service === "svc:resources" ||
    service === "svc:meta" ||
    service === "svc:fs" ||
    service === "svc:local-agent"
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
      message: "This operation is unavailable to a browser session",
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
      readonly hostKind: ComputerUseHostKind;
      readonly connectionGeneration: number;
      readonly ownerId: string;
      readonly managed: boolean;
      readonly accessVersion?: NodeAccessVersion;
      readonly irohTransport: ComputerUseIrohTransport | null;
      readonly maxTtlSeconds: number | undefined;
      readonly accessDeadline: number | undefined;
      readonly serviceSessions: boolean;
      readonly supportsLocalAgent: boolean;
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

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);

const resolveNodeAccess$ = command(
  async (
    { get, set },
    connectionId: string,
    signal: AbortSignal,
    services: readonly RemoteService[],
    options:
      | { kind: "dial" | "renew"; service: ComputerService; chrome: boolean }
      | { kind: "grant"; terminal: boolean },
  ): Promise<NodeAccess> => {
    const auth = get(organizationAuthContext$);
    const runId = auth.tokenType === "agent" ? auth.runId : null;
    const params = {
      orgId: auth.orgId,
      userId: auth.userId,
      services,
      established: options.kind === "renew" || options.kind === "grant",
    };
    // The web profile picker needs the same effective grant as the agent.
    // A signed-in owner session alone never confers Chrome access.
    const chrome = "chrome" in options && options.chrome;
    const access =
      auth.tokenType === "session" && !chrome
        ? await set(
            resolveBrowserNodeAccess$,
            {
              ...params,
              targetHostId: connectionId,
              terminal: "terminal" in options && options.terminal,
            },
            signal,
          )
        : (auth.tokenType === "agent" ||
              (chrome && auth.tokenType === "session")) &&
            "service" in options
          ? await set(
              resolveGrantedNodeAccess$,
              {
                ...params,
                runId,
                chrome,
                service: options.service,
                targetHostId: connectionId.toLowerCase(),
              },
              signal,
            )
          : { status: "not_authorized" as const };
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
      hostKind: access.hostKind,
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
      supportsLocalAgent: access.supportsLocalAgent,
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
  // Browser operations are projected from Control, never individual grants.
  "svc:chrome": null,
  "svc:chrome-profiles": null,
  "svc:exec": "exec",
  "svc:fs": "fs",
  "svc:local-agent": "exec",
  "svc:meta": "fs",
  "svc:resources": "resources",
  tcp: "forward",
} as const satisfies Record<NodeTunnelService, RemoteService | null>);

function mapNodeTunnelServices(
  services: readonly NodeTunnelService[],
): RemoteService[] {
  return services.flatMap((service) => {
    return serviceForScope[service] ?? [];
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

// Rollout fallback (surface: new App/API -> older installed okou-node).
// Pre-node.local-agent.v1 nodes reject unknown operations in Control tickets,
// so strip svc:local-agent from mixed browser requests until the node minimum
// supported version floor requires node.local-agent.v1.
// Follow-up: agency-deployment-compatibility-cleanup once the floor advances.
function filterSupportedServices(
  services: readonly NodeTunnelService[],
  supportsLocalAgent: boolean,
): readonly NodeTunnelService[] {
  return supportsLocalAgent
    ? services
    : services.filter((target) => {
        return target !== "svc:local-agent";
      });
}

function matchesService(
  operations: readonly NodeTunnelService[],
  service: "control" | "network",
) {
  return operations.every((op) => {
    return (op === "tcp") === (service === "network");
  });
}

const deviceDial = nodeTunnelContract.connectV3;
const threadDial = threadNodeContract.connectV3;
const connectV3 = Object.freeze({
  ...deviceDial,
  query: union([deviceDial.query, threadDial.query]),
  body: union([deviceDial.body, threadDial.body]),
  responses: {
    ...deviceDial.responses,
    200: union([deviceDial.responses[200], threadDial.responses[200]]),
  },
});
const connectV3Body$ = bodyResultOf(connectV3);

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
  if (!body.ok || !("bridge" in body.data) || !body.data.bridge) {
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
        ne(computerUseHosts.hostKind, "android"),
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
      relayRegions: relay?.relayRegions,
      relayToken: relay?.relayToken,
      directAddrs,
    };
  },
);

// An extension ticket always represents a single operation. The scope cannot
// be widened during reauthentication or inherited from an owner session.
const requestedAccess$ = command(
  async (
    { get },
    services: readonly NodeTunnelService[],
    service: ComputerService,
    signal: AbortSignal,
  ) => {
    if (!matchesService(services, service)) {
      return { response: deviceAccessRequired };
    }
    if (
      hasDisallowedBrowserServices(
        get(organizationAuthContext$).tokenType,
        services,
      )
    ) {
      return { response: servicesNotAllowed };
    }
    const chrome = services.some((target) => {
      return target === "svc:chrome" || target === "svc:chrome-profiles";
    });
    const wantsLocalAgent = services.includes("svc:local-agent");
    let allowedServices = services;
    if (chrome || wantsLocalAgent) {
      const flags = await get(features$);
      signal.throwIfAborted();
      if (
        chrome &&
        (services.length !== 1 ||
          !isFeatureEnabled(FeatureSwitchKey.OkouChromeExtension, flags))
      ) {
        return { response: hostUnsupported };
      }
      if (
        wantsLocalAgent &&
        !isFeatureEnabled(FeatureSwitchKey.LocalCodingAgents, flags)
      ) {
        allowedServices = services.filter((target) => {
          return target !== "svc:local-agent";
        });
        if (allowedServices.length === 0) {
          return { response: hostUnsupported };
        }
      }
    }
    return { chrome, services: allowedServices };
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
  if (!("connectionId" in body.data)) {
    return deviceAccessRequired;
  }
  const { service, renewEndpoint } = get(queryOf(nodeTunnelContract.connectV3));
  const request = await set(
    requestedAccess$,
    body.data.services,
    service,
    signal,
  );
  signal.throwIfAborted();
  if (request.response) {
    return request.response;
  }
  const { chrome, services } = request;
  const bridgeNonce = await get(verifiedBridgeNonce$);
  signal.throwIfAborted();
  if (bridgeNonce === null) {
    return deviceAccessRequired;
  }

  const access = await set(
    resolveNodeAccess$,
    body.data.connectionId,
    signal,
    mapNodeTunnelServices(services),
    { kind: renewEndpoint ? "renew" : "dial", service, chrome },
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    return access.response;
  }
  const grantedServices = filterSupportedServices(
    services,
    access.supportsLocalAgent,
  );
  if (!access.serviceSessions || grantedServices.length === 0) {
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
    scope: grantedServices,
    service,
    chromeRunId: access.runId,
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

const authorizeStreamBody$ = bodyResultOf(nodeTunnelContract.authorizeStream);
const authorizeStream$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(authorizeStreamBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { connectionId, operation, sessionId } = body.data;
  const terminal = operation === "terminal";
  const auth = get(organizationAuthContext$);
  // Audit each interactive grant at issuance.
  const recordAccess = async (
    status: number,
    connectionKind: ComputerUseHostKind | null,
  ) => {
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
      connectionId,
      connectionKind,
      details: auditDetailsSql({
        operation: terminal ? "terminal" : "remote_desktop",
        status,
      }),
    });
    await set(writeDb$).execute(sql`SELECT ${event}`);
    signal.throwIfAborted();
  };
  const denied = await set(
    checkReverification$,
    terminal ? "terminal" : "remoteDesktop",
  );
  signal.throwIfAborted();
  if (denied) {
    await recordAccess(denied.status, null);
    signal.throwIfAborted();
    return denied;
  }
  const access = await set(
    resolveNodeAccess$,
    connectionId,
    signal,
    [terminal ? "exec" : "desktop"],
    { kind: "grant", terminal },
  );
  signal.throwIfAborted();
  if (access.status === "denied") {
    await recordAccess(access.response.status, null);
    signal.throwIfAborted();
    return access.response;
  }

  if (
    !access.serviceSessions ||
    !access.ownerSession ||
    !access.irohTransport ||
    !access.accessVersion
  ) {
    await recordAccess(409, access.hostKind);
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
  await recordAccess(200, access.hostKind);
  signal.throwIfAborted();
  return { status: 200 as const, body: grant };
});

// Installed iOS releases register this path. Retire the route with the iOS
// floor. Paired streams are unsupported and no pairing keys are issued.
const retiredPairStream$ = command(({ set }, _signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  return hostUnsupported;
});

// The shell capability applies only to agent tokens.
const nodeTunnelAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session", "agent"],
  agentAccess: "computer-use:shell:write",
} as const;

const sessionTunnelAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

const connectDevice$ = authRoute(nodeTunnelAuth, connectV3Inner$);
const connectThread$ = authRoute(
  {
    requireOrganization: true,
    missingOrganizationStatus: 401,
    accept: ["session", "agent"],
    agentAccess: "sandbox-node:publish",
  },
  command(async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const body = await get(connectV3Body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    if (!("threadId" in body.data)) {
      return notFound("No matching Thread node");
    }
    return set(connectThreadNode$, body.data, signal);
  }),
);
const connect$ = command(({ get, set }, signal: AbortSignal) => {
  return get(queryOf(connectV3)).service === "sandbox"
    ? set(connectThread$, signal)
    : set(connectDevice$, signal);
});

export const nodeTunnelRoutes: readonly RouteEntry[] = [
  ...threadNodeRoutes,
  { route: nodeTunnelContract.keys, handler: keysInner$ },
  {
    route: nodeTunnelContract.authorizeStream,
    handler: authRoute(sessionTunnelAuth, authorizeStream$),
  },
  {
    route: nodeTunnelContract.pairStream,
    handler: authRoute(sessionTunnelAuth, retiredPairStream$),
  },
  {
    route: connectV3,
    handler: connect$,
  },
];
