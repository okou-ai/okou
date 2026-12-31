import { remoteDeviceSyncContract } from "@okouai/api-contracts/contracts/remote-device-sync";
import { syncRemoteDevices$ } from "../services/remote-device-sync";
import { HTTPException } from "hono/http-exception";
import { registeredEndpointSql } from "../services/computer-use-endpoint";
import {
  requestRemoteBatch$,
  approveRemoteBatch$,
  standaloneRequest,
  readStandaloneRequest$,
} from "../services/remote-batch-approval";

import {
  checkReverification$,
  verificationDecision$,
  recordVerification$,
  verificationRequired,
} from "../auth/reverification";
import {
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
} from "@okouai/api-contracts/contracts/client-headers";
import { shareConnection$ } from "../services/remote-sharing";
import { remoteDirectoryTransforms } from "@okouai/api-contracts/client-transforms/remote-directory";
import {
  changeRemoteService$,
  type ServiceChange,
} from "../services/remote-service-change";
import {
  readRemoteDeviceDirectory$,
  remoteDeviceView,
} from "../services/remote-device-directory";
import {
  updateRemoteDevice$,
  deleteRemoteDevice$,
} from "../services/remote-device-mutation";
import { command, computed } from "ccstate";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  remoteDevicesContract,
  REMOTE_UPDATE_CAPABILITY,
  type RemoteDirectoryDevice,
  type RemoteBatchRequest,
} from "@okouai/api-contracts/contracts/remote-devices";
import { remoteApprovalRequests as requests } from "@okouai/db/schema/remote-approval-request";
import {
  remoteIdentity$,
  agentCredential$,
  sandboxActivity$,
} from "../auth/remote";

import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { catalogAdmission } from "../../lib/agent-catalog-relay";
import { NODE_AGENT_CATALOG } from "@okouai/api-contracts/contracts/node-tunnel";
import { and, eq, inArray, isNull } from "drizzle-orm";
import {
  computerUseHostAvailability$,
  hostAvailabilityFields,
} from "../services/computer-use.service";
import { settle } from "../utils";
import { computerReleases$ } from "./remote-device-releases";
import {
  badRequestMessage,
  conflict,
  providerUnavailable,
  notFound,
} from "../../lib/error";
import { issueRemoteAgentSession } from "../auth/tokens";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import {
  requestComputerUpdate$,
  publishChatThreadDetailChangedSafely$,
  publishComputerUseAccessChangedSafely$,
  publishRemoteDevicesChangedSafely$,
  publishMemberSignal$,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  ownedConnection,
  type RemoteDeviceOwner,
  remoteDeviceStatementTime,
} from "../services/remote-device-access";
import { computerAccessPolicy$ } from "../services/computer-access-limit";

const missing = notFound("Remote device not found");
const flags$ = createUserFeatureSwitchContext(organizationAuthContext$);
const standaloneEnabled$ = computed(async (get) => {
  // Standalone credential admission already checked the live rollout.
  return (
    get(organizationAuthContext$).tokenType === "remote-agent" ||
    isFeatureEnabled(FeatureSwitchKey.RemoteAgentSessions, await get(flags$))
  );
});
const ownerAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

const agentAuth = {
  ...ownerAuth,
  accept: ["agent", "remote-agent"],
  remoteAgent: true,
  agentAccess: true,
} as const;

const updateAuth = {
  ...ownerAuth,
  accept: ["session", "agent"],
  agentAccess: "computer-use:update",
} as const;

function directoryItem({ services, ...device }: RemoteDirectoryDevice) {
  const resource = services?.find(({ service }) => {
    return service === "resources";
  });
  return {
    ...device,
    services: services?.flatMap(({ service, ...policy }) => {
      return service === "resources" ? [] : [{ service, ...policy }];
    }),
    ...(resource
      ? {
          resourcePolicy: {
            action: resource.action,
            expiresAt: resource.expiresAt,
          },
        }
      : {}),
  };
}

const catalog$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const request = await get(bodyResultOf(remoteDevicesContract.agentCatalog));
  signal.throwIfAborted();
  if (!request.ok) {
    return request.response;
  }
  const owner = get(organizationAuthContext$);
  if ((await get(verificationDecision$)) === false) {
    return verificationRequired;
  }
  const namespace = currentRequestRuntime()?.storage.AGENT_CATALOG;
  if (!namespace) {
    return providerUnavailable("Catalog relay unavailable");
  }
  const rows = await get(db$)
    .select({
      id: computerUseHosts.id,
      capabilities: computerUseHosts.supportedCapabilities,
    })
    .from(computerUseHosts)
    .where(
      and(
        ownedConnection(owner),
        inArray(computerUseHosts.id, request.data.connections),
      ),
    );
  signal.throwIfAborted();
  const hosts = rows
    .filter((row) => {
      return (
        row.capabilities.includes(NODE_AGENT_CATALOG) &&
        row.capabilities.includes("node.agent.v1") &&
        row.capabilities.includes("node.terminal.v1")
      );
    })
    .map(({ id }) => {
      return id;
    });
  if (!hosts.length) {
    return badRequestMessage("No eligible computers");
  }
  const lease = await catalogAdmission(namespace, owner, get(request$).url, {
    role: "viewer",
    hosts,
  });
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      ...lease,
      connections: hosts,
    },
  };
});

const sync$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const owner = get(organizationAuthContext$);
  const flags = await get(flags$);
  signal.throwIfAborted();
  if (!isFeatureEnabled(FeatureSwitchKey.RemoteDeviceLocalSync, flags)) {
    return missing;
  }
  const { since } = get(queryOf(remoteDeviceSyncContract.read));
  const body = await set(syncRemoteDevices$, owner, since, signal);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const owner = get(organizationAuthContext$);
  const devices = await set(
    readRemoteDeviceDirectory$,
    owner,
    undefined,
    signal,
  );
  signal.throwIfAborted();
  const policy = devices.some((device) => {
    return device.services;
  })
    ? await get(computerAccessPolicy$)
    : undefined;
  const durations =
    policy && (policy.enabled || policy.hours !== null)
      ? policy.durations
      : undefined;
  signal.throwIfAborted();
  // Installed iOS only displays Off, Always or a single deadline. A partial
  // grant must not look like Always or offer a device-wide approval.
  // Remove the filter after both iOS floors require scoped grants (#56083).
  const ios = get(request$).header(CLIENT_TYPE_HEADER) === CLIENT_TYPE_IOS;
  const visible =
    ios && get(request$).header("X-Okou-Service-Access") !== "1"
      ? devices.filter(({ batchAccess, unifiedAccess }) => {
          return !batchAccess || unifiedAccess;
        })
      : devices;
  return {
    status: 200 as const,
    body: {
      devices: visible.map((device) => {
        return directoryItem(
          device.services && durations
            ? { ...device, accessDurations: durations }
            : device,
        );
      }),
    },
  };
});

const readAgentDirectory$ = command(
  async ({ get, set }, inspect: string | undefined, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const auth = get(remoteIdentity$);
    const credential = get(agentCredential$);
    if (
      auth.tokenType !== "agent" ||
      !credential ||
      !auth.capabilities.includes("computer-use:write")
    ) {
      return [];
    }
    const devices = await set(
      readRemoteDeviceDirectory$,
      auth,
      {
        active: credential.active,
        inspect,
        includeSoftware: auth.capabilities.includes(updateAuth.agentAccess),
      },
      signal,
    );
    signal.throwIfAborted();
    return devices.map(directoryItem);
  },
);

const listForAgent$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!(await get(standaloneEnabled$))) {
    return missing;
  }
  signal.throwIfAborted();
  const devices = await set(
    readAgentDirectory$,
    get(queryOf(remoteDevicesContract.listForAgent)).inspect,
    signal,
  );
  return { status: 200 as const, body: { devices } };
});

// Installed CLIs use the directory response to construct Chat action links.
const listForRun$ = command(async ({ get, set }, signal: AbortSignal) => {
  const activity = await get(sandboxActivity$);
  signal.throwIfAborted();
  if (!activity) {
    return notFound("Remote device discovery is unavailable for this Run");
  }
  const devices = await set(
    readAgentDirectory$,
    get(queryOf(remoteDevicesContract.listForRun)).inspect,
    signal,
  );
  return {
    status: 200 as const,
    body: { devices, chatThreadId: activity.threadId },
  };
});

const renameDevice$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.rename));
  const body = await get(bodyResultOf(remoteDevicesContract.rename));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const row = await set(
    updateRemoteDevice$,
    { userId: owner.userId, orgId: owner.orgId, connectionId: deviceId },
    get(agentCredential$)?.active,
    { displayName: body.data.displayName, nameCustomized: true },
    signal,
  );
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  await set(publishRemoteDevicesChangedSafely$, owner);
  signal.throwIfAborted();
  return { status: 200 as const, body: remoteDeviceView(row) };
});

export const notifyDesktopHostsAccessChanged$ = command(
  async (
    { get, set },
    input: {
      readonly owner: RemoteDeviceOwner;
      readonly deviceId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const hosts = await get(db$)
      .select({
        id: computerUseHosts.id,
        hostKind: computerUseHosts.hostKind,
        endpointId: registeredEndpointSql,
      })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.id, input.deviceId),
          eq(computerUseHosts.orgId, input.owner.orgId),
          eq(computerUseHosts.userId, input.owner.userId),
          eq(computerUseHosts.status, "online"),
          isNull(computerUseHosts.revokedAt),
        ),
      );
    signal.throwIfAborted();
    for (const host of hosts) {
      const target = {
        userId: input.owner.userId,
        orgId: input.owner.orgId,
        connectionId: host.id,
        hostKind: host.hostKind,
        endpointId: host.endpointId,
      };
      set(publishComputerUseAccessChangedSafely$, target);
    }
  },
);

const setSharing$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.setSharing));
  const body = await get(bodyResultOf(remoteDevicesContract.setSharing));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const decision =
    body.data.scope === "private" ? null : await get(verificationDecision$);
  const restrictAudience = decision === false;
  if (decision === true) {
    await set(recordVerification$, "deviceSharing", true);
  }
  signal.throwIfAborted();
  const outcome = await set(
    shareConnection$,
    owner,
    deviceId,
    { access: body.data, restrictAudience },
    signal,
  );
  signal.throwIfAborted();
  if (outcome === "verificationRequired") {
    // A stale session can still reduce the audience. Only log actual denials.
    await set(recordVerification$, "deviceSharing", false);
    signal.throwIfAborted();
    return verificationRequired;
  }
  if (outcome === "missing") {
    return missing;
  }
  if (outcome === "invalid") {
    return badRequestMessage("Choose other members of this organization");
  }
  return { status: 204 as const, body: undefined };
});

const applyServiceChange$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner,
    deviceId: string,
    change: ServiceChange,
    signal: AbortSignal,
  ) => {
    const changed = await set(
      changeRemoteService$,
      owner,
      deviceId,
      change,
      signal,
    );
    signal.throwIfAborted();
    if (!changed) {
      return missing;
    }
    await set(
      notifyDesktopHostsAccessChanged$,
      {
        owner: { orgId: owner.orgId, userId: changed.hostOwnerId },
        deviceId,
      },
      signal,
    );
    await set(publishRemoteDevicesChangedSafely$, owner);
    signal.throwIfAborted();
    if (change.action === "approve") {
      await set(publishChatThreadDetailChangedSafely$, owner, change.threadId);
    }
    signal.throwIfAborted();
    return { status: 200 as const, body: changed };
  },
);

const createAgentSession$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (!(await get(standaloneEnabled$))) {
      return missing;
    }
    signal.throwIfAborted();
    set(setResHeader$, "Cache-Control", "private, no-store");
    const body = await get(
      bodyResultOf(remoteDevicesContract.createAgentSession),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    return {
      status: 200 as const,
      body: issueRemoteAgentSession(
        get(organizationAuthContext$),
        body.data.connect,
      ),
    };
  },
);

const submitRequest$ = command(
  async ({ get, set }, request: RemoteBatchRequest, signal: AbortSignal) => {
    const owner = get(remoteIdentity$);
    const credential = get(agentCredential$);
    if (
      !credential ||
      owner.tokenType !== "agent" ||
      !owner.capabilities.includes("computer-use:write")
    ) {
      return missing;
    }
    const saved = await set(
      requestRemoteBatch$,
      owner,
      credential.active,
      request,
      signal,
    );
    signal.throwIfAborted();
    return saved
      ? { status: 204 as const, body: undefined }
      : badRequestMessage("Invalid remote approval request");
  },
);

const requestBatch$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(remoteDevicesContract.requestBatch));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const activity = await get(sandboxActivity$);
  signal.throwIfAborted();
  if (activity?.threadId !== body.data.threadId) {
    return badRequestMessage("Invalid remote approval request");
  }
  return set(submitRequest$, body.data, signal);
});

const requestAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!(await get(standaloneEnabled$))) {
    return missing;
  }
  signal.throwIfAborted();
  const body = await get(bodyResultOf(remoteDevicesContract.requestAccess));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return set(submitRequest$, body.data, signal);
});

const accessRequest$ = command(async ({ get, set }, signal: AbortSignal) => {
  // Owners also review requests from MCP, which does not issue standalone Agent sessions.
  if (
    get(organizationAuthContext$).tokenType !== "session" &&
    !(await get(standaloneEnabled$))
  ) {
    return missing;
  }
  signal.throwIfAborted();
  set(setResHeader$, "Cache-Control", "no-store");
  const { actionId } = get(pathParamsOf(remoteDevicesContract.accessRequest));
  const request = await set(
    readStandaloneRequest$,
    get(remoteIdentity$),
    actionId,
    get(agentCredential$)?.active,
    signal,
  );
  return request ? { status: 200 as const, body: request } : missing;
});

const approveRequest$ = command(
  async (
    { get, set },
    request: RemoteBatchRequest & { expiresIn: ComputerAccessDuration },
    signal: AbortSignal,
  ) => {
    const owner = get(organizationAuthContext$);
    const denied = await set(checkReverification$, "serviceAccess");
    signal.throwIfAborted();
    if (denied) {
      return denied;
    }
    const { durations } = await get(computerAccessPolicy$);
    signal.throwIfAborted();
    if (!durations.includes(request.expiresIn)) {
      return conflict("Review the current computer access duration limit.");
    }
    const devices = await set(approveRemoteBatch$, owner, request, signal);
    signal.throwIfAborted();
    if (!devices) {
      return conflict(
        "Refresh the remote device permissions before approving.",
      );
    }
    for (const device of devices) {
      await set(
        notifyDesktopHostsAccessChanged$,
        {
          owner: { orgId: owner.orgId, userId: device.ownerId },
          deviceId: device.id,
        },
        signal,
      );
      signal.throwIfAborted();
    }
    signal.throwIfAborted();
    await set(publishRemoteDevicesChangedSafely$, owner);
    signal.throwIfAborted();
    if ("threadId" in request) {
      await set(publishChatThreadDetailChangedSafely$, owner, request.threadId);
    }
    signal.throwIfAborted();
    return { status: 204 as const, body: undefined };
  },
);

const approveBatch$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(remoteDevicesContract.approveBatch));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return set(approveRequest$, body.data, signal);
});

const decideAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(remoteDevicesContract.decideAccess));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { actionId } = get(pathParamsOf(remoteDevicesContract.decideAccess));
  const pending = and(
    standaloneRequest(get(organizationAuthContext$), actionId),
    isNull(requests.approvedAt),
    isNull(requests.deniedAt),
  );
  if (body.data.action === "deny") {
    const [row] = await set(writeDb$)
      .update(requests)
      .set({ deniedAt: remoteDeviceStatementTime() })
      .where(pending)
      .returning({ id: requests.id });
    signal.throwIfAborted();
    return row ? { status: 204 as const, body: undefined } : missing;
  }
  const [row] = await get(db$)
    .select({ items: requests.payload })
    .from(requests)
    .where(pending)
    .limit(1);
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  return set(
    approveRequest$,
    { actionId, items: row.items, expiresIn: body.data.expiresIn },
    signal,
  );
});

const setServiceAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(
    pathParamsOf(remoteDevicesContract.setServiceAccess),
  );
  const body = await get(bodyResultOf(remoteDevicesContract.setServiceAccess));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  if (body.data.action === "allow" || body.data.action === "approve") {
    const denied = await set(checkReverification$, "serviceAccess");
    signal.throwIfAborted();
    if (denied) {
      return denied;
    }
  }
  if (
    body.data.action === "allow" ||
    (body.data.action === "approve" && body.data.expiresIn)
  ) {
    const { expiresIn = "1h" } = body.data;
    const { durations, hours } = await get(computerAccessPolicy$);
    signal.throwIfAborted();
    if (expiresIn === "2h" ? hours === 1 : !durations.includes(expiresIn)) {
      return {
        status: 403 as const,
        body: {
          error: {
            code: "COMPUTER_ACCESS_LIMIT",
            message: "Choose a shorter computer access duration",
          },
        },
      };
    }
  }
  const result = await set(
    applyServiceChange$,
    owner,
    deviceId,
    body.data,
    signal,
  );
  if (result.status !== 200) {
    return result;
  }
  return { status: 204 as const, body: undefined };
});

// Older clients can still call the device-wide route. Computers require a service.
const setAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(bodyResultOf(remoteDevicesContract.setAccess));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  if (body.data.mode !== "denied") {
    const denied = await set(checkReverification$, "deviceAccess");
    signal.throwIfAborted();
    if (denied) {
      return denied;
    }
  }
  return badRequestMessage("Select a computer service to change its access");
});

const deleteDevice$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.delete));
  const deleted = await set(
    deleteRemoteDevice$,
    owner,
    deviceId,
    get(agentCredential$)?.active,
    signal,
  );
  signal.throwIfAborted();
  if (!deleted) {
    return missing;
  }
  set(publishComputerUseAccessChangedSafely$, {
    orgId: owner.orgId,
    userId: owner.userId,
    connectionId: deleted.id,
    hostKind: deleted.hostKind,
    endpointId: deleted.endpointId,
  });
  await set(publishMemberSignal$, owner, "computerUseHostsChanged");
  signal.throwIfAborted();
  await set(publishRemoteDevicesChangedSafely$, owner);
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

const approve$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { threadId } = get(
    pathParamsOf(remoteDevicesContract.approveConnection),
  );
  const body = await get(bodyResultOf(remoteDevicesContract.approveConnection));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  // Old iOS -> new API. Remove when the iOS floors require service-aware approvals (#56083).
  if (get(request$).header(CLIENT_TYPE_HEADER) !== CLIENT_TYPE_IOS) {
    return badRequestMessage(
      "Request approval for a specific computer service",
    );
  }
  const result = await set(
    applyServiceChange$,
    owner,
    body.data.deviceId,
    { service: "ios-connection", action: "approve", threadId },
    signal,
  );
  if (result.status === 404) {
    return result;
  }
  const { id, displayName, expiresAt } = result.body;
  return {
    status: 200 as const,
    body: {
      id,
      displayName,
      accessAllowed: true,
      accessExpiresAt: expiresAt?.toISOString() ?? null,
    },
  };
});

const updateBody$ = bodyResultOf(remoteDevicesContract.update);
const updateComputer$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(updateBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.update));
  const owner = get(organizationAuthContext$);
  const [row] = await get(db$)
    .select({ host: hostAvailabilityFields })
    .from(computerUseHosts)
    .where(
      and(ownedConnection(owner, deviceId), get(agentCredential$)?.active),
    );
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  return set(
    sendComputerUpdate$,
    row.host,
    body.data.currentVersion,
    undefined,
    signal,
  );
});

const sendComputerUpdate$ = command(
  async (
    { set },
    host: Pick<
      typeof computerUseHosts.$inferSelect,
      keyof typeof hostAvailabilityFields
    >,
    currentVersion: string,
    sessions: ReadonlyMap<string, Date | null> | undefined,
    signal: AbortSignal,
  ) => {
    if (
      host.appVersion !== currentVersion ||
      !host.supportedCapabilities.includes(REMOTE_UPDATE_CAPABILITY)
    ) {
      return conflict("Refresh the computer list or update on the computer.");
    }
    const availability = await set(computerUseHostAvailability$, host, signal, {
      sessions,
    });
    signal.throwIfAborted();
    if (!availability.online || !host.irohTransport) {
      return conflict("The computer is offline");
    }
    const result = await settle(
      set(requestComputerUpdate$, {
        ...host,
        connectionId: host.id,
        endpointId: host.irohTransport.endpointId,
      }),
      signal,
    );
    signal.throwIfAborted();
    if (!result.ok) {
      return providerUnavailable("Could not confirm update delivery");
    }
    return result.value
      ? { status: 202 as const, body: undefined }
      : conflict("The computer is offline");
  },
);

const updateMany$ = command(async ({ get, set }, signal: AbortSignal) => {
  const flags = await get(flags$);
  signal.throwIfAborted();
  if (!isFeatureEnabled(FeatureSwitchKey.WorkspaceMode, flags)) {
    return missing;
  }
  const body = await get(bodyResultOf(remoteDevicesContract.updateMany));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const versions = new Map(
    body.data.devices.map(({ deviceId, currentVersion }) => {
      return [deviceId.toLowerCase(), currentVersion];
    }),
  );
  if (versions.size !== body.data.devices.length) {
    return badRequestMessage("Select each device only once.");
  }
  const owner = get(organizationAuthContext$);
  const rows = await get(db$)
    .select({
      host: hostAvailabilityFields,
      validatedAt: computerUseHosts.sessionValidatedAt,
    })
    .from(computerUseHosts)
    .where(
      and(
        ownedConnection(owner),
        inArray(computerUseHosts.id, [...versions.keys()]),
      ),
    );
  signal.throwIfAborted();

  // Reuse the same owned host snapshot for session checks and live presence.
  const sessions = new Map(
    rows.map(({ host, validatedAt }) => {
      return [host.id, validatedAt];
    }),
  );
  const sent: string[] = [];
  // Availability can refresh an expired session in PostgreSQL. Keep those
  // writes serial even when several hosts need validation in this request.
  for (const { host } of rows) {
    signal.throwIfAborted();
    // The IN predicate only returns IDs from this map.
    const version = versions.get(host.id)!;
    const result = await settle(
      set(sendComputerUpdate$, host, version, sessions, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!result.ok) {
      if (
        result.error instanceof HTTPException &&
        result.error.status === 503
      ) {
        continue;
      }
      throw result.error;
    }
    if (result.value.status === 202) {
      sent.push(host.id);
    }
  }
  return { status: 200 as const, body: { sent } };
});

const manageAuth = {
  ...ownerAuth,
  accept: ["session", "agent"],
  agentAccess: "computer-use:write",
} as const;

export const remoteDevicesRoutes: readonly RouteEntry[] = [
  {
    route: remoteDeviceSyncContract.read,
    handler: authRoute(ownerAuth, sync$),
  },
  {
    route: remoteDevicesContract.agentCatalog,
    handler: authRoute(ownerAuth, catalog$),
  },
  {
    route: remoteDevicesContract.list,
    handler: authRoute(ownerAuth, list$),
    responseTransforms: remoteDirectoryTransforms,
  },
  {
    route: remoteDevicesContract.releases,
    handler: authRoute(updateAuth, computerReleases$),
  },
  {
    route: remoteDevicesContract.update,
    handler: authRoute(updateAuth, updateComputer$),
  },
  {
    route: remoteDevicesContract.updateMany,
    handler: authRoute(ownerAuth, updateMany$),
  },
  {
    route: remoteDevicesContract.listForAgent,
    handler: authRoute(agentAuth, listForAgent$),
  },
  {
    route: remoteDevicesContract.listForRun,
    handler: authRoute({ ...agentAuth, accept: ["agent"] }, listForRun$),
  },
  {
    route: remoteDevicesContract.rename,
    handler: authRoute(manageAuth, renameDevice$),
  },
  {
    route: remoteDevicesContract.setSharing,
    handler: authRoute(ownerAuth, setSharing$),
  },
  {
    route: remoteDevicesContract.createAgentSession,
    handler: authRoute(
      { ...ownerAuth, reverify: "serviceAccess" },
      createAgentSession$,
    ),
  },
  {
    route: remoteDevicesContract.requestAccess,
    handler: authRoute(agentAuth, requestAccess$),
  },
  {
    route: remoteDevicesContract.accessRequest,
    handler: authRoute(
      {
        ...agentAuth,
        accept: ["session", "agent", "remote-agent"],
        agentAccess: "computer-use:write",
      },
      accessRequest$,
    ),
  },
  {
    route: remoteDevicesContract.decideAccess,
    handler: authRoute(ownerAuth, decideAccess$),
  },
  {
    route: remoteDevicesContract.requestBatch,
    handler: authRoute({ ...agentAuth, accept: ["agent"] }, requestBatch$),
  },
  {
    route: remoteDevicesContract.approveBatch,
    handler: authRoute(ownerAuth, approveBatch$),
  },
  {
    route: remoteDevicesContract.setServiceAccess,
    handler: authRoute(ownerAuth, setServiceAccess$),
  },
  {
    route: remoteDevicesContract.setAccess,
    handler: authRoute(ownerAuth, setAccess$),
  },
  {
    route: remoteDevicesContract.delete,
    handler: authRoute(manageAuth, deleteDevice$),
  },
  {
    route: remoteDevicesContract.approveConnection,
    handler: authRoute(
      { ...ownerAuth, reverify: "connectionApproval" },
      approve$,
    ),
  },
];
