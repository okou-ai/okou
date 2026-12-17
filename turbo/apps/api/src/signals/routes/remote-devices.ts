import { supportsServiceSessions } from "@okouai/api-contracts/contracts/node-tunnel";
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
import { phoneUseDevices } from "@okouai/db/runtime/phone-use";
import {
  readRemoteDeviceDirectory$,
  remoteDeviceView,
  connectionFields,
  ownedConnection,
  resolveTarget$,
  type Connection,
} from "../services/remote-device-directory";
import {
  auditEventSql,
  auditDetailsSql,
  remoteConnectionAuditSql,
} from "../services/audit-event-sql";
import { command } from "ccstate";
import {
  remoteDevicesContract,
  REMOTE_UPDATE_CAPABILITY,
  type RemoteDeviceConnectionKind,
  type RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, exists, isNull, ne, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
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
  publishPhoneUseDevicesChanged,
  publishRemoteDevicesChangedSafely,
  publishUserSignal,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  remoteDeviceRunActive,
  remoteDeviceStatementTime,
  type RemoteDeviceOwner,
} from "../services/remote-device-access";
import { computerAccessPolicy$ } from "../services/computer-access-limit";
import type { Capability } from "@okouai/api-contracts/contracts/capabilities";

function deviceAudit(
  remoteDevices: Connection,
  action:
    | "device.created"
    | "device.renamed"
    | "device.access_changed"
    | "device.deleted",
  threadId?: string,
) {
  return auditEventSql({
    orgId: remoteDevices.orgId,
    userId: remoteDevices.userId,
    type: "remote_device",
    action,
    deviceId: remoteDevices.id,
    connectionId: remoteDevices.id,
    connectionKind: remoteDevices === computerUseHosts ? "desktop" : "ios",
    threadId,
    details: auditDetailsSql({
      displayName: remoteDevices.displayName,
      allowed: remoteDevices.accessAllowed,
      expiresAt: remoteDevices.accessExpiresAt,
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

const discoveryCapabilities = [
  ["desktop", "computer-use:write"],
  ["ios", "phone-use:read"],
] as const satisfies readonly (readonly [
  RemoteDeviceConnectionKind,
  Capability,
])[];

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
    discoveryCapabilities.map(([kind]) => {
      return kind;
    }),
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
  const kinds = discoveryCapabilities.flatMap(([kind, capability]) => {
    return capabilities.includes(capability) ? [kind] : [];
  });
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
  const devices = await set(
    readRemoteDeviceDirectory$,
    auth,
    kinds,
    {
      active,
      inspect: get(queryOf(remoteDevicesContract.listForRun)).inspect,
      includeSoftware: capabilities.includes(updateAuth.requiredCapability),
    },
    signal,
  );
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
  const remoteDevices = await set(resolveTarget$, owner, deviceId, signal);
  signal.throwIfAborted();
  const remoteDeviceFields = connectionFields(remoteDevices);
  const [row] = await set(writeDb$)
    .update(remoteDevices)
    .set({ displayName: body.data.displayName, nameCustomized: true })
    .where(managedConnection(remoteDevices, owner, deviceId))
    .returning({
      ...remoteDeviceFields,
      auditEventId: deviceAudit(remoteDevices, "device.renamed").as(
        "audit_event_id",
      ),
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
          ...(supportsServiceSessions(host.supportedCapabilities) &&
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
    const closed =
      !close ||
      (await set(
        revokeRemotePipes$,
        servicePipes(owner.orgId, deviceId, owner.userId, changed.services),
        signal,
      ));
    await set(
      notifyDesktopHostsAccessChanged$,
      {
        owner,
        deviceId,
        revoked: !changed.managed && changed.revoked,
        services: changed.services,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!closed) {
      return revocationPending(503);
    }
    await publishRemoteDevicesChangedSafely(owner);
    signal.throwIfAborted();
    if (change.action === "approve") {
      await publishChatThreadDetailChangedSafely(owner.userId, change.threadId);
    }
    signal.throwIfAborted();
    return { status: 200 as const, body: changed };
  },
);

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
  if (body.data.action === "allow") {
    const { expiresIn } = body.data;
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

const updatePhoneDeviceAccess$ = command(
  async (
    { set },
    args: {
      readonly where: ReturnType<typeof and>;
      readonly allowed: boolean;
      readonly expiresAt: Date | null | ReturnType<typeof sql>;
      readonly expiresDistinct: ReturnType<typeof sql>;
      readonly threadId?: string;
    },
    signal: AbortSignal,
  ) => {
    const fields = connectionFields(phoneUseDevices);
    const db = set(writeDb$);
    const [changed] = await db
      .update(phoneUseDevices)
      .set({
        accessAllowed: args.allowed,
        accessExpiresAt: args.expiresAt,
      })
      .where(
        and(
          args.where,
          or(
            ne(phoneUseDevices.accessAllowed, args.allowed),
            args.expiresDistinct,
          ),
        ),
      )
      .returning({
        ...fields,
        auditEventId: deviceAudit(
          phoneUseDevices,
          "device.access_changed",
          args.threadId,
        ).as("audit_event_id"),
      });
    signal.throwIfAborted();
    if (changed) {
      return changed;
    }
    const [existing] = await db
      .select(fields)
      .from(phoneUseDevices)
      .where(args.where)
      .limit(1);
    signal.throwIfAborted();
    return existing ?? null;
  },
);

const setAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.setAccess));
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
  const remoteDevices = await set(resolveTarget$, owner, deviceId, signal);
  signal.throwIfAborted();
  if (remoteDevices === computerUseHosts) {
    return badRequestMessage("Select a computer service to change its access");
  }
  const expiresAt =
    body.data.mode === "until"
      ? new Date(body.data.expiresAt)
      : body.data.mode === "for"
        ? new Date(nowDate().getTime() + body.data.hours * 3_600_000)
        : null;
  if (expiresAt !== null && expiresAt <= nowDate()) {
    return badRequestMessage(
      "Remote device access expiry must be in the future",
    );
  }
  const row = await set(
    updatePhoneDeviceAccess$,
    {
      where: ownedConnection(remoteDevices, owner, deviceId),
      allowed: body.data.mode !== "denied",
      expiresAt,
      expiresDistinct: sql`${remoteDevices.accessExpiresAt} IS DISTINCT FROM ${sql.param(expiresAt, remoteDevices.accessExpiresAt)}::timestamp`,
    },
    signal,
  );
  if (!row) {
    return missing;
  }
  await publishRemoteDevicesChangedSafely(owner);
  signal.throwIfAborted();
  return { status: 200 as const, body: remoteDeviceView(row) };
});

const deleteDevice$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.delete));
  const db = set(writeDb$);
  const table = await set(resolveTarget$, owner, deviceId, signal);
  signal.throwIfAborted();
  const [deleted] = await db
    .delete(table)
    .where(managedConnection(table, owner, deviceId))
    .returning({
      id: table.id,
      supportedCapabilities:
        table === computerUseHosts
          ? computerUseHosts.supportedCapabilities
          : sql`'[]'::jsonb`.mapWith(computerUseHosts.supportedCapabilities),
      generation:
        table === computerUseHosts
          ? computerUseHosts.connectionGeneration
          : phoneUseDevices.generation,
      auditEventId:
        table === computerUseHosts
          ? remoteConnectionAuditSql(
              computerUseHosts,
              "desktop",
              "connection.node_removed",
              sql`${computerUseHosts.sessionId} LIKE ${NODE_HOST_SESSION_PREFIX + "%"} AND ${computerUseHosts.revokedAt} IS NULL`,
            ).as("audit_event_id")
          : remoteConnectionAuditSql(table, "ios", "connection.deleted").as(
              "audit_event_id",
            ),
    });
  signal.throwIfAborted();
  // A retry after a failed Worker acknowledgement has no host row left.
  if (table === computerUseHosts) {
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
  }
  if (!deleted) {
    return missing;
  }
  if (table === computerUseHosts) {
    publishComputerUseAccessRevokedSafely({
      orgId: owner.orgId,
      userId: owner.userId,
      hostId: deleted.id,
      supportedCapabilities: deleted.supportedCapabilities,
      connectionGeneration: deleted.generation,
    });
    await publishUserSignal([owner.userId], "computerUseHostsChanged");
  } else {
    await publishPhoneUseDevicesChanged(owner);
  }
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
  const remoteDevices = await set(
    resolveTarget$,
    owner,
    body.data.deviceId,
    signal,
  );
  signal.throwIfAborted();
  if (remoteDevices === computerUseHosts) {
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
  }
  const ownedThread = exists(
    new QueryBuilder()
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, threadId),
          eq(chatThreads.orgId, owner.orgId),
          eq(chatThreads.userId, owner.userId),
        ),
      ),
  );
  const approvalExpiry = sql`CASE
    WHEN ${and(eq(remoteDevices.accessAllowed, true), isNull(remoteDevices.accessExpiresAt))}
    THEN NULL
    ELSE GREATEST(${remoteDevices.accessExpiresAt}, ${remoteDeviceStatementTime()} + INTERVAL '1 hour')
  END`;
  const row = await set(
    updatePhoneDeviceAccess$,
    {
      where: and(
        ownedConnection(remoteDevices, owner, body.data.deviceId),
        ownedThread,
      ),
      allowed: true,
      expiresAt: approvalExpiry,
      expiresDistinct: sql`${remoteDevices.accessExpiresAt} IS DISTINCT FROM (${approvalExpiry})`,
      threadId,
    },
    signal,
  );
  if (row) {
    await Promise.all([
      publishChatThreadDetailChangedSafely(owner.userId, threadId),
      publishRemoteDevicesChangedSafely(owner),
    ]);
    signal.throwIfAborted();
  }
  return row ? { status: 200 as const, body: remoteDeviceView(row) } : missing;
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
    .where(managedConnection(computerUseHosts, owner, deviceId));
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
  const availability = await set(
    computerUseHostAvailability$,
    host,
    nowDate(),
    signal,
  );
  signal.throwIfAborted();
  if (!availability.online) {
    return conflict("The computer is offline");
  }
  const result = await settle(
    requestComputerUpdate({ ...host, hostId: host.id }, signal),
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
  table: Connection,
  owner: RemoteDeviceOwner & { tokenType: string; runId?: string },
  id: string,
) {
  return and(
    ownedConnection(table, owner, id),
    owner.tokenType === "agent"
      ? table === computerUseHosts && owner.runId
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
