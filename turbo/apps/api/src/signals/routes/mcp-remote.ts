import {
  mcpConnectContract,
  mcpDialerContract,
} from "@okouai/api-contracts/contracts/mcp-connect";
import type { NodeTunnelService } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  computerServicePolicy,
  remoteApprovalScope,
  remoteBatchPath,
  type RemoteService,
  type ComputerService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed } from "ccstate";
import type { infer as Infer } from "zod";
import { randomUUID } from "node:crypto";
import { env } from "../../lib/env";
import type { AgentIdentity } from "../../types/auth";
import { remoteCredentialActive } from "../auth/remote";
import {
  requestRemoteBatch$,
  readStandaloneRequest$,
} from "../services/remote-batch-approval";
import { httpError, conflict, providerUnavailable } from "../../lib/error";
import { now } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import { verifyClerkComputerUseMembership } from "../external/clerk";
import type { RouteEntry } from "../route-entry";
import { resolveGrantedNodeAccess$ } from "../services/computer-use.service";
import {
  loadUserFeatureSwitchContext$,
  createUserFeatureSwitchContext,
} from "../services/feature-switches.service";
import { resolveIrohRelaySession$ } from "../services/iroh-transport";
import type { NodeAccessVersion } from "../services/node-access-versions";
import {
  issuePermit,
  readPermit,
  type DialerPermit,
} from "../services/mcp-dialer";
import { signNodeTicket } from "../services/node-ticket";
import { readRemoteDeviceDirectory$ } from "../services/remote-device-directory";

const denied = httpError(
  403,
  "FORBIDDEN",
  "Device or operation is not authorized for this Agent",
);
const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
const agent$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "oauth") {
    return;
  }
  const identity: AgentIdentity = {
    tokenType: "agent",
    userId: auth.userId,
    orgId: auth.orgId,
    capabilities: auth.scopes.includes("okou:remote:connect")
      ? ["computer-use:write", "computer-use:shell:write"]
      : ["computer-use:write"],
  };
  return { identity, active: remoteCredentialActive(auth.expiresAt) };
});
const directory$ = command(
  async ({ get, set }, inspect: boolean, signal: AbortSignal) => {
    const agent = get(agent$);
    signal.throwIfAborted();
    if (!agent) {
      return;
    }
    return await set(
      readRemoteDeviceDirectory$,
      agent.identity,
      {
        active: agent.active,
        ...(inspect ? { inspect: "all" } : {}),
        includeSoftware: false,
        dialer: inspect,
      },
      signal,
    );
  },
);
const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(mcpConnectContract.list));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { actionId } = body.data;
  if (actionId) {
    const agent = get(agent$);
    if (!agent) {
      return denied;
    }
    const request = await set(
      readStandaloneRequest$,
      agent.identity,
      actionId,
      agent.active,
      signal,
    );
    if (!request) {
      return denied;
    }
    return { status: 200 as const, body: { actionId, status: request.status } };
  }
  const devices = await set(directory$, true, signal);
  if (!devices) {
    return denied;
  }
  const features = await get(features$);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      devices: devices.map((device) => {
        return {
          deviceId: device.id,
          name: device.displayName,
          status: device.status ?? "unknown",
          shared: device.sharedWithMe === true,
          connections: device.connections.map((connection) => {
            return {
              ...connection,
              supportsAgent:
                connection.supportsAgent === true &&
                isFeatureEnabled(FeatureSwitchKey.LocalCodingAgents, features),
              supportsBrowser:
                connection.supportsBrowser === true &&
                isFeatureEnabled(
                  FeatureSwitchKey.OkouChromeExtension,
                  features,
                ),
            };
          }),
          services: device.services,
          serviceSessions: device.serviceSessions === true,
          supportsTunnelV3: device.supportsTunnelV3 === true,
          control: computerServicePolicy(
            device.services ?? [],
            "control",
            now(),
          ),
          network: computerServicePolicy(
            device.services ?? [],
            "network",
            now(),
          ),
        };
      }),
    },
  };
});

const requestAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(mcpConnectContract.requestAccess));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { deviceId, service } = body.data;
  const agent = get(agent$);
  signal.throwIfAborted();
  if (
    !agent ||
    !agent.identity.capabilities.includes("computer-use:shell:write")
  ) {
    return denied;
  }
  const device = (await set(directory$, false, signal))?.find((item) => {
    return item.id === deviceId;
  });
  const policy = computerServicePolicy(device?.services ?? [], service, now());
  if (!policy || policy.action === "deny") {
    return denied;
  }
  if (policy.action === "allow") {
    return {
      status: 200 as const,
      body: { deviceId, service, action: "allow" },
    };
  }
  const scope = device && remoteApprovalScope(device, service);
  if (!scope) {
    return denied;
  }
  const actionId = randomUUID();
  const items = JSON.stringify([
    {
      deviceId,
      service,
      reason: body.data.reason ?? "Use this device from an external Agent",
      operations: scope.services.map((item) => {
        return item.service;
      }),
    },
  ]);
  const saved = await set(
    requestRemoteBatch$,
    agent.identity,
    agent.active,
    { actionId, items },
    signal,
  );
  signal.throwIfAborted();
  if (!saved) {
    return denied;
  }
  const url = new URL(remoteBatchPath, env("APP_URL"));
  url.searchParams.set("actionId", actionId);
  return {
    status: 200 as const,
    body: {
      action: "ask",
      deviceId,
      service,
      actionId,
      authorizationUrl: url.href,
    },
  };
});

type TicketRequest = Infer<typeof mcpDialerContract.ticket.body>;
type Scope = NodeTunnelService | "svc:agent-pty" | "svc:agent-sessions";
type Access = {
  exp: number;
  userId: string;
  orgId: string;
  deviceId: string;
  service: ComputerService;
};
function scopeFor(
  service: ComputerService,
  operation: TicketRequest["operation"],
): Scope | undefined {
  if (service === "network") {
    return operation === "connect" || operation === "tcp" ? "tcp" : undefined;
  }
  if (operation === "tcp") {
    return;
  }
  return operation === "connect" ? "svc:fs" : `svc:${operation}`;
}

function grantServices(scope: Scope): RemoteService[] {
  switch (scope) {
    case "svc:chrome":
    case "svc:chrome-profiles": {
      return [];
    }
    case "tcp": {
      return ["forward"];
    }
    case "svc:resources": {
      return ["resources"];
    }
    case "svc:fs": {
      return ["fs"];
    }
    default: {
      return ["exec"];
    }
  }
}

const access$ = command(
  async (
    { set },
    actor: Access,
    operation: TicketRequest["operation"],
    established: boolean,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, deviceId, service } = actor;
    const scope = scopeFor(service, operation);
    if (!scope) {
      return { error: denied };
    }
    const chrome = scope === "svc:chrome" || scope === "svc:chrome-profiles";
    const localAgent = scope === "svc:agent-sessions";
    const terminal = localAgent || scope === "svc:agent-pty";
    if (chrome || localAgent) {
      const features = await set(
        loadUserFeatureSwitchContext$,
        orgId,
        userId,
        signal,
      );
      signal.throwIfAborted();
      if (
        !isFeatureEnabled(
          chrome
            ? FeatureSwitchKey.OkouChromeExtension
            : FeatureSwitchKey.LocalCodingAgents,
          features,
        )
      ) {
        return { error: denied };
      }
    }
    const grant = await set(
      resolveGrantedNodeAccess$,
      {
        orgId,
        userId,
        targetHostId: deviceId,
        service,
        services: grantServices(scope),
        chrome,
        terminal,
        localAgent,
        established,
        dialerTerminal: terminal,
        credentialActive: remoteCredentialActive(actor.exp),
      },
      signal,
    );
    signal.throwIfAborted();
    if (grant.status === "host_offline") {
      return { error: conflict("Device is offline") };
    }
    if (
      grant.status !== "allowed" ||
      (grant.hostKind === "android" && scope !== "svc:fs" && scope !== "tcp") ||
      !grant.accessVersion ||
      !grant.serviceSessions ||
      !grant.irohTransport
    ) {
      return { error: denied };
    }
    return {
      grant,
      version: grant.accessVersion,
      transport: grant.irohTransport,
      scope,
    };
  },
);

const connect$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const body = await get(bodyResultOf(mcpConnectContract.connect));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const agent = get(agent$);
  signal.throwIfAborted();
  if (
    auth.tokenType !== "oauth" ||
    !agent?.identity.capabilities.includes("computer-use:shell:write")
  ) {
    return denied;
  }
  const { deviceId, service, challenge } = body.data;
  const { userId, orgId, clientId } = auth;
  const access = await set(
    access$,
    { userId, orgId, deviceId, service, exp: auth.expiresAt },
    "connect",
    false,
    signal,
  );
  if (access.error) {
    return access.error;
  }
  const { grant, version, transport } = access;
  const issued = Math.floor(now() / 1000);
  const expiresAt = Math.min(
    auth.expiresAt,
    issued + 3600,
    grant.accessDeadline ?? Infinity,
  );
  if (expiresAt <= issued) {
    return denied;
  }
  const permit = await issuePermit({
    userId,
    orgId,
    clientId,
    deviceId,
    service,
    challenge,
    exp: expiresAt,
    endpointId: transport.endpointId,
    generation: version.generation,
    memberId: version.memberId,
    revision: version[service],
  });
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { deviceId, service, expiresAt, permit },
  };
});

function sameGrant(actor: DialerPermit, version: NodeAccessVersion) {
  return (
    version.generation === actor.generation &&
    version.memberId === actor.memberId &&
    version[actor.service] === actor.revision
  );
}

const ticket$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(bodyResultOf(mcpDialerContract.ticket));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { operation, verifier, permit, renewEndpoint } = body.data;
  const actor = await readPermit(permit, verifier, signal);
  if (
    !actor ||
    (renewEndpoint && renewEndpoint !== actor.endpointId) ||
    !(await verifyClerkComputerUseMembership(actor, signal))
  ) {
    return denied;
  }
  const access = await set(
    access$,
    actor,
    operation,
    renewEndpoint !== undefined,
    signal,
  );
  if (access.error) {
    return access.error;
  }
  const { version, transport, grant, scope } = access;
  const { userId, orgId, deviceId, service, endpointId, exp } = actor;
  if (transport.endpointId !== endpointId || !sameGrant(actor, version)) {
    return denied;
  }
  const relay = renewEndpoint
    ? null
    : await set(
        resolveIrohRelaySession$,
        { userId, orgId, targetRelayUrls: transport.relayUrls },
        signal,
      );
  signal.throwIfAborted();
  if (!renewEndpoint && !relay && !transport.directAddrs.length) {
    return providerUnavailable("No route to the requested device");
  }
  const accessDeadline = Math.min(exp, grant.accessDeadline ?? Infinity);
  if (accessDeadline <= Math.floor(now() / 1000)) {
    return denied;
  }
  const ticket = signNodeTicket({
    nodeId: deviceId,
    userId,
    orgId,
    service,
    endpointId,
    scope: [scope],
    browserSessionId: actor.browserSessionId,
    accessVersion: version,
    maxTtlSeconds: grant.maxTtlSeconds,
    accessDeadline,
  });
  return {
    status: 200 as const,
    body: {
      ...ticket,
      expiresAt: exp,
      service,
      target: {
        nodeId: deviceId,
        endpointId,
        relayUrls: relay?.relayUrls ?? [],
        relayToken: relay?.relayToken,
        directAddrs: renewEndpoint ? [] : transport.directAddrs,
      },
    },
  };
});

const readAuth = {
  accept: ["oauth"],
  requireOrganization: true,
  oauthScope: "okou:remote:read",
} as const;
const connectAuth = { ...readAuth, oauthScope: "okou:remote:connect" } as const;
export const mcpRemoteRoutes: readonly RouteEntry[] = [
  { route: mcpConnectContract.list, handler: authRoute(readAuth, list$) },
  {
    route: mcpConnectContract.requestAccess,
    handler: authRoute(connectAuth, requestAccess$),
  },
  {
    route: mcpConnectContract.connect,
    handler: authRoute(connectAuth, connect$),
  },
];
export const mcpDialerRoutes: readonly RouteEntry[] = [
  { route: mcpDialerContract.ticket, handler: ticket$ },
];
