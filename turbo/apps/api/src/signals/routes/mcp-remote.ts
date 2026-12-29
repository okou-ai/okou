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
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { command, computed } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";
import type { infer as Infer } from "zod";
import { randomUUID } from "node:crypto";
import { env } from "../../lib/env";
import { mcpServerConfig } from "../../lib/mcp-server-config";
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
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  computerUseHostAvailability$,
  hostAvailabilityFields,
  resolveGrantedNodeAccess$,
} from "../services/computer-use.service";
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
import {
  ownedConnection,
  readRemoteDeviceDirectory$,
} from "../services/remote-device-directory";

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

// Non-interactive installs don't put the binary on PATH. Keep the device
// authorization grant and the resulting host credential inside this CLI.
const node = '"$HOME/.local/bin/okou-node"';
// Normalize the label from older CLIs without swallowing a failed status command.
const status = `(details=$(${node} status --verbose) && printf '%s\\n' "$details" | sed 's/^Host ID:/Connection ID:/')`;
const enroll$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(mcpConnectContract.enroll));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const agent = get(agent$);
  if (!agent?.identity.capabilities.includes("computer-use:shell:write")) {
    return denied;
  }
  const { connectionId } = body.data;
  if (!connectionId) {
    const config = mcpServerConfig();
    if (!config) {
      return providerUnavailable("MCP is temporarily unavailable");
    }
    const origin = new URL(config.resource).origin.replaceAll(
      "'",
      String.raw`'\''`,
    );
    return {
      status: 200 as const,
      body: {
        status: "prepare",
        inspect: `(test -x ${node} || curl -fsSL https://node.okou.ai | sh -s -- --install-only --dir "$HOME/.local/bin") && ${status}`,
        login: `${status} | grep -Eq '^Enrolled: +no$' && ${node} login --api-url '${origin}' </dev/null && ${status}`,
        steps: [
          "Run inspect on the requested host as the intended OS user. It installs the CLI if missing. If you lack a shell there, give the commands to the user. Never enroll a different machine.",
          "If already enrolled, skip login. Otherwise run login once, keep it running and show the user its sign-in link and user code for approval with the same Okou account and organization. Stop on denial, expiry or failure.",
          "Call remote_enroll with only connectionId from the Connection ID line. Never send credentials, configuration files or tokens. Wait for ownership verification before installing.",
        ],
      },
    };
  }

  const [row] = await get(db$)
    .select({ host: hostAvailabilityFields })
    .from(computerUseHosts)
    .where(
      and(
        ownedConnection(agent.identity, connectionId),
        agent.active,
        eq(computerUseHosts.hostKind, "standalone"),
        isNotNull(computerUseHosts.nodeCredentialHash),
      ),
    );
  signal.throwIfAborted();
  if (!row) {
    return denied;
  }
  const { host } = row;
  // Only a fresh enrollment has never started. Losing presence later must
  // not cause the agent to reinstall a service.
  if (host.connectionGeneration === 0) {
    return {
      status: 200 as const,
      body: {
        status: "install_required",
        connectionId: host.id,
        install: `${status} | grep -Eq '^Connection ID: +${host.id}$' && ${status} | grep -Eq '^Service file: .* [(]not installed[)]$' && ${node} install </dev/null && ${status}`,
        next: "Run install once on the same host only if no service is installed or running. Check local service status and call remote_enroll with the same connectionId again. A foreground process in a container is not a persistent service. Never repeat an uncertain install.",
      },
    };
  }
  const { online } = await set(computerUseHostAvailability$, host, signal);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      connectionId: host.id,
      status: online ? "online" : "offline",
      next: online
        ? "Check local status for background service persistence. Match connectionId to connections[].id in remote_list to check Control and Network grants separately."
        : `Inspect local status and run ${node} doctor on the host. Do not repeat login or install.`,
    },
  };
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
        connectionId: deviceId,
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
    hostKind: grant.hostKind,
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
  { route: mcpConnectContract.enroll, handler: authRoute(readAuth, enroll$) },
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
