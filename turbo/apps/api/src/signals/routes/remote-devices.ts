import {
  requestRemoteBatch$,
  approveRemoteBatch$,
} from "../services/remote-batch-approval";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  createUserFeatureSwitchContext,
  loadUserFeatureSwitchContext$,
} from "../services/feature-switches.service";
import { isTunnelV3Enabled } from "../services/iroh-transport";
import {
  supportsServiceSessions,
  supportsV3ServiceSessions,
} from "@okouai/api-contracts/contracts/node-tunnel";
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
import { remotePipes } from "@okouai/db/schema/remote-sharing";
import { NODE_HOST_SESSION_PREFIX } from "../services/computer-use-host-auth.service";
import { shareConnection$ } from "../services/remote-sharing";
import {
  revocationPending,
  revokeRemotePipes$,
  servicePipes,
} from "../services/remote-pipes";
import {
  changeRemoteService$,
  type ServiceChange,
} from "../services/remote-service-change";
import {
  readRemoteDeviceDirectory$,
  remoteDeviceView,
  connectionFields,
  ownedConnection,
} from "../services/remote-device-directory";
import {
  auditEventSql,
  auditDetailsSql,
  remoteConnectionAuditSql,
} from "../services/audit-event-sql";
import { command, computed } from "ccstate";
import {
  remoteDevicesContract,
  REMOTE_UPDATE_CAPABILITY,
  type RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { and, eq, isNull, sql } from "drizzle-orm";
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
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import {
  requestComputerUpdate,
  publishChatThreadDetailChangedSafely,
  publishComputerUseAccessChangedSafely,
  publishComputerUseAccessRevokedSafely,
  publishRemoteDevicesChangedSafely,
  publishMemberSignal,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  remoteDeviceRunActive,
  type RemoteDeviceOwner,
} from "../services/remote-device-access";
import { computerAccessPolicy$ } from "../services/computer-access-limit";

function renameAudit() {
  return auditEventSql({
    orgId: computerUseHosts.orgId,
    userId: computerUseHosts.userId,
    type: "remote_device",
    action: "device.renamed",
    deviceId: computerUseHosts.id,
    connectionId: computerUseHosts.id,
    connectionKind: "desktop",
    details: auditDetailsSql({
      displayName: computerUseHosts.displayName,
      allowed: computerUseHosts.accessAllowed,
      expiresAt: computerUseHosts.accessExpiresAt,
    }),
  });
}
const missing = notFound("Remote device not found");
const ownerAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

const runAuth = {
  ...ownerAuth,
  accept: ["agent"],
  requiredCapability: "connector:read",
} as const;

const updateAuth = {
  ...ownerAuth,
  accept: ["session", "agent"],
  requiredCapability: "computer-use:update",
} as const;

function directoryItem({ services, ...device }: RemoteDeviceDirectoryItem) {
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

const listForRun$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    throw new Error("Remote device discovery requires Run authentication");
  }
  const capabilities = auth.capabilities ?? [];
  const db = get(db$);
  const active = remoteDeviceRunActive(auth, auth.runId);
  const [run] = await db
    .select({ chatThreadId: activeAgentRuns.chatThreadId })
    .from(activeAgentRuns)
    .where(and(eq(activeAgentRuns.runId, auth.runId), active))
    .limit(1);
  signal.throwIfAborted();
  if (!run?.chatThreadId) {
    return notFound("Remote device discovery is unavailable for this Run");
  }
  const devices = capabilities.includes("computer-use:write")
    ? await set(
        readRemoteDeviceDirectory$,
        auth,
        {
          active,
          inspect: get(queryOf(remoteDevicesContract.listForRun)).inspect,
          includeSoftware: capabilities.includes(updateAuth.requiredCapability),
        },
        signal,
      )
    : [];
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      chatThreadId: run.chatThreadId,
      devices: devices.map(directoryItem),
    },
  };
});

function legacyDirectoryItem({
  connections,
  ...device
}: RemoteDeviceDirectoryItem) {
  return { ...device, channels: connections };
}

const legacyList$ = command(async ({ set }, signal: AbortSignal) => {
  const { body } = await set(list$, signal);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { devices: body.devices.map(legacyDirectoryItem) },
  };
});

const retired$ = command(() => {
  return missing;
});
const renameDevice$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.rename));
  const body = await get(bodyResultOf(remoteDevicesContract.rename));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const [row] = await set(writeDb$)
    .update(computerUseHosts)
    .set({ displayName: body.data.displayName, nameCustomized: true })
    .where(managedConnection(owner, deviceId))
    .returning({
      ...connectionFields(),
      auditEventId: renameAudit().as("audit_event_id"),
    });
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  await publishRemoteDevicesChangedSafely(owner);
  signal.throwIfAborted();
  return { status: 200 as const, body: remoteDeviceView(row) };
});

const notifyDesktopHostsAccessChanged$ = command(
  async (
    { get },
    input: {
      readonly owner: RemoteDeviceOwner;
      readonly deviceId: string;
      readonly revoked: boolean;
      readonly services: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const hosts = await get(db$)
      .select({
        id: computerUseHosts.id,
        supportedCapabilities: computerUseHosts.supportedCapabilities,
        connectionGeneration: computerUseHosts.connectionGeneration,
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
        hostId: host.id,
        supportedCapabilities: host.supportedCapabilities,
        connectionGeneration: host.connectionGeneration,
      };
      if (input.revoked) {
        const network = input.services.includes("forward");
        const control = input.services.some((service) => {
          return service !== "forward";
        });
        publishComputerUseAccessRevokedSafely({
          ...target,
          agentsOnly: true,
          ...((supportsServiceSessions(host.supportedCapabilities) ||
            supportsV3ServiceSessions(host.supportedCapabilities)) &&
          network !== control
            ? { service: network ? ("network" as const) : ("control" as const) }
            : {}),
        });
      }
      publishComputerUseAccessChangedSafely(target);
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
  if (outcome === "pending") {
    return revocationPending(503);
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
    const close =
      change.action === "deny" || change.action === "ask" || changed.revoked;
    await set(
      notifyDesktopHostsAccessChanged$,
      {
        owner: { orgId: owner.orgId, userId: changed.hostOwnerId },
        deviceId,
        revoked: !changed.managed && changed.revoked,
        services: changed.services,
      },
      signal,
    );
    const closed =
      !close ||
      (await set(
        revokeRemotePipes$,
        servicePipes(owner.orgId, deviceId, owner.userId, changed.services),
        signal,
      ));
    signal.throwIfAborted();
    if (!closed) {
      return revocationPending(503);
    }
    await publishRemoteDevicesChangedSafely(owner);
    signal.throwIfAborted();
    if (change.action === "approve") {
      await publishChatThreadDetailChangedSafely(owner, change.threadId);
    }
    signal.throwIfAborted();
    return { status: 200 as const, body: changed };
  },
);

const batchFeatures$ = createUserFeatureSwitchContext(organizationAuthContext$);
const batchEnabled$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.RemoteBatchApproval,
    await get(batchFeatures$),
  );
});

const requestBatch$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const enabled = await get(batchEnabled$);
  signal.throwIfAborted();
  if (!enabled) {
    return missing;
  }
  const body = await get(bodyResultOf(remoteDevicesContract.requestBatch));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  if (
    owner.tokenType !== "agent" ||
    !owner.capabilities?.includes("computer-use:write")
  ) {
    return missing;
  }
  const saved = await set(
    requestRemoteBatch$,
    owner,
    owner.runId,
    body.data,
    signal,
  );
  signal.throwIfAborted();
  return saved
    ? { status: 204 as const, body: undefined }
    : badRequestMessage("Invalid remote approval request");
});

const approveBatch$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const enabled = await get(batchEnabled$);
  signal.throwIfAborted();
  if (!enabled) {
    return missing;
  }
  const body = await get(bodyResultOf(remoteDevicesContract.approveBatch));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const denied = await set(checkReverification$, "serviceAccess");
  signal.throwIfAborted();
  if (denied) {
    return denied;
  }
  const { durations } = await get(computerAccessPolicy$);
  signal.throwIfAborted();
  if (!durations.includes(body.data.expiresIn)) {
    return conflict("Review the current computer access duration limit.");
  }
  const devices = await set(approveRemoteBatch$, owner, body.data, signal);
  signal.throwIfAborted();
  if (!devices) {
    return conflict("Refresh the remote device permissions before approving.");
  }
  for (const device of devices) {
    await set(
      notifyDesktopHostsAccessChanged$,
      {
        owner: { orgId: owner.orgId, userId: device.ownerId },
        deviceId: device.id,
        revoked: false,
        services: device.items.flatMap((item) => {
          return item.operations;
        }),
      },
      signal,
    );
    signal.throwIfAborted();
  }
  signal.throwIfAborted();
  await publishRemoteDevicesChangedSafely(owner);
  signal.throwIfAborted();
  await publishChatThreadDetailChangedSafely(owner, body.data.threadId);
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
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
  const db = set(writeDb$);
  const [deleted] = await db
    .delete(computerUseHosts)
    .where(managedConnection(owner, deviceId))
    .returning({
      id: computerUseHosts.id,
      supportedCapabilities: computerUseHosts.supportedCapabilities,
      generation: computerUseHosts.connectionGeneration,
      auditEventId: remoteConnectionAuditSql(
        computerUseHosts,
        "desktop",
        "connection.node_removed",
        sql`${computerUseHosts.sessionId} LIKE ${NODE_HOST_SESSION_PREFIX + "%"} AND ${computerUseHosts.revokedAt} IS NULL`,
      ).as("audit_event_id"),
    });
  signal.throwIfAborted();
  // A retry after a failed Worker acknowledgement has no host row left.
  const ownedPipes = and(
    eq(remotePipes.connectionId, deviceId),
    eq(remotePipes.ownerId, owner.userId),
    eq(remotePipes.orgId, owner.orgId),
    owner.tokenType === "agent"
      ? remoteDeviceRunActive(owner, owner.runId)
      : undefined,
  );
  const pending =
    !deleted &&
    (
      await db
        .select({ id: remotePipes.pipeId })
        .from(remotePipes)
        .where(ownedPipes)
        .limit(1)
    ).length > 0;
  if (!(await set(revokeRemotePipes$, ownedPipes, signal))) {
    return revocationPending(409);
  }
  if (pending) {
    return { status: 204 as const, body: undefined };
  }
  if (!deleted) {
    return missing;
  }
  publishComputerUseAccessRevokedSafely({
    orgId: owner.orgId,
    userId: owner.userId,
    hostId: deleted.id,
    supportedCapabilities: deleted.supportedCapabilities,
    connectionGeneration: deleted.generation,
  });
  await publishMemberSignal(owner, "computerUseHostsChanged");
  signal.throwIfAborted();
  await publishRemoteDevicesChangedSafely(owner);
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
  if (result.status === 503) {
    return badRequestMessage("Waiting for previous access to close");
  }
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
    .where(managedConnection(owner, deviceId));
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  const { host } = row;
  if (
    host.appVersion !== body.data.currentVersion ||
    !host.supportedCapabilities.includes(REMOTE_UPDATE_CAPABILITY)
  ) {
    return conflict("Refresh the computer list or update on the computer.");
  }
  const flags = await set(
    loadUserFeatureSwitchContext$,
    owner.orgId,
    owner.userId,
    signal,
  );
  signal.throwIfAborted();
  const v3 = isTunnelV3Enabled(flags);
  const availability = await set(
    computerUseHostAvailability$,
    host,
    nowDate(),
    signal,
    { v3 },
  );
  signal.throwIfAborted();
  if (!availability.online) {
    return conflict("The computer is offline");
  }
  const result = await settle(
    requestComputerUpdate({ ...host, hostId: host.id }, signal, v3),
    signal,
  );
  signal.throwIfAborted();
  if (!result.ok) {
    return providerUnavailable("Could not confirm update delivery");
  }
  return result.value
    ? { status: 202 as const, body: undefined }
    : conflict("The computer is offline");
});

const manageAuth = {
  ...ownerAuth,
  accept: ["session", "agent"],
  requiredCapability: "computer-use:write",
} as const;
function managedConnection(
  owner: RemoteDeviceOwner & { tokenType: string; runId?: string },
  id: string,
) {
  return and(
    ownedConnection(owner, id),
    owner.tokenType === "agent"
      ? owner.runId
        ? remoteDeviceRunActive(owner, owner.runId)
        : sql`false`
      : undefined,
  );
}

export const remoteDevicesRoutes: readonly RouteEntry[] = [
  {
    route: remoteDevicesContract.list,
    handler: authRoute(ownerAuth, list$),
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
    route: remoteDevicesContract.listForRun,
    handler: authRoute(runAuth, listForRun$),
  },
  {
    route: remoteDevicesContract.legacyList,
    handler: authRoute(ownerAuth, legacyList$),
  },
  {
    route: remoteDevicesContract.create,
    handler: authRoute(ownerAuth, retired$),
  },
  {
    route: remoteDevicesContract.rename,
    handler: authRoute(manageAuth, renameDevice$),
  },
  {
    route: remoteDevicesContract.moveConnection,
    handler: authRoute(ownerAuth, retired$),
  },
  {
    route: remoteDevicesContract.legacyMove,
    handler: authRoute(ownerAuth, retired$),
  },
  {
    route: remoteDevicesContract.setSharing,
    handler: authRoute(ownerAuth, setSharing$),
  },
  {
    route: remoteDevicesContract.requestBatch,
    handler: authRoute(runAuth, requestBatch$),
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
    route: remoteDevicesContract.approve,
    handler: authRoute(ownerAuth, retired$),
  },
  {
    route: remoteDevicesContract.approveConnection,
    handler: authRoute(
      { ...ownerAuth, reverify: "connectionApproval" },
      approve$,
    ),
  },
];
