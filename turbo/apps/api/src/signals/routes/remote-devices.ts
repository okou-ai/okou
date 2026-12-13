import { shareableHost } from "../services/remote-audience";
import { remotePipes } from "@okouai/db/schema/remote-sharing";
import { shareConnection$ } from "../services/remote-sharing";
import {
  revocationPending,
  revokeRemotePipes$,
  servicePipes,
} from "../services/remote-pipes";
import { servicePermissionsEnabled$ } from "../services/remote-service-feature";
import { changeRemoteService$ } from "../services/remote-service-change";
import { hasServiceGrants } from "../services/remote-service-access";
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
  type RemoteDeviceConnectionKind,
  type RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, exists, isNull, ne, or, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { badRequestMessage, notFound } from "../../lib/error";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import {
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
  return {
    status: 200 as const,
    body: { devices: devices.map(directoryItem) },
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
    { active, inspect: get(queryOf(remoteDevicesContract.listForRun)).inspect },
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
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const hosts = await get(db$)
      .select({
        id: computerUseHosts.id,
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
        connectionGeneration: host.connectionGeneration,
      };
      if (input.revoked) {
        publishComputerUseAccessRevokedSafely({ ...target, agentsOnly: true });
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
  const outcome = await set(
    shareConnection$,
    owner,
    deviceId,
    body.data,
    signal,
  );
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
  const changed = await set(
    changeRemoteService$,
    owner,
    deviceId,
    body.data,
    signal,
  );
  signal.throwIfAborted();
  if (!changed) {
    return missing;
  }
  const close =
    body.data.action === "deny" ||
    body.data.action === "ask" ||
    (body.data.service === "mac" && changed.revoked);
  const closed =
    !close ||
    (await set(
      revokeRemotePipes$,
      servicePipes(owner.orgId, deviceId, owner.userId, body.data.service),
      signal,
    ));
  await set(
    notifyDesktopHostsAccessChanged$,
    {
      owner,
      deviceId,
      revoked: !changed.managed && changed.revoked,
    },
    signal,
  );
  signal.throwIfAborted();
  if (!closed) {
    return revocationPending(503);
  }
  await publishRemoteDevicesChangedSafely(owner);
  signal.throwIfAborted();
  if (body.data.action === "approve") {
    await publishChatThreadDetailChangedSafely(
      owner.userId,
      body.data.threadId,
    );
  }
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

const requiresService$ = command(
  async (
    { get },
    table: Connection,
    owner: RemoteDeviceOwner,
    id: string,
    signal: AbortSignal,
  ) => {
    if (table !== computerUseHosts) {
      return false;
    }
    if (await get(servicePermissionsEnabled$)) {
      return true;
    }
    signal.throwIfAborted();
    const [scoped] = await get(db$)
      .select({ id: computerUseHosts.id })
      .from(computerUseHosts)
      .where(
        and(
          ownedConnection(table, owner, id),
          or(shareableHost(), hasServiceGrants()),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return Boolean(scoped);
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
  const remoteDevices = await set(resolveTarget$, owner, deviceId, signal);
  signal.throwIfAborted();
  if (await set(requiresService$, remoteDevices, owner, deviceId, signal)) {
    return badRequestMessage("Select a computer service to change its access");
  }
  signal.throwIfAborted();
  const remoteDeviceFields = connectionFields(remoteDevices);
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
  const allowed = body.data.mode !== "denied";
  const db = set(writeDb$);
  // Serialize grant changes on this registration and compare with the policy
  // being replaced. Only a shorter deadline or a denial cuts live sessions.
  const previous = db.$with("previous_access").as(
    db
      .select({
        shortened: sql`${remoteDevices.accessAllowed}
        AND (${remoteDevices.accessExpiresAt} IS NULL OR
          ${remoteDevices.accessExpiresAt} > ${sql.param(expiresAt, remoteDevices.accessExpiresAt)}::timestamp)`
          .mapWith(pgBooleanDecoder)
          .as("shortened"),
      })
      .from(remoteDevices)
      .where(ownedConnection(remoteDevices, owner, deviceId))
      .for("update"),
  );
  const [changed] = await db
    .with(previous)
    .update(remoteDevices)
    .set({
      accessAllowed: allowed,
      accessExpiresAt: expiresAt,
    })
    .from(previous)
    .where(
      and(
        ownedConnection(remoteDevices, owner, deviceId),
        or(
          ne(remoteDevices.accessAllowed, allowed),
          sql`${remoteDevices.accessExpiresAt} IS DISTINCT FROM ${sql.param(expiresAt, remoteDevices.accessExpiresAt)}::timestamp`,
        ),
      ),
    )
    .returning({
      ...remoteDeviceFields,
      shortened: previous.shortened,
      auditEventId: deviceAudit(remoteDevices, "device.access_changed").as(
        "audit_event_id",
      ),
    });
  signal.throwIfAborted();
  const row =
    changed ??
    (
      await db
        .select(remoteDeviceFields)
        .from(remoteDevices)
        .where(ownedConnection(remoteDevices, owner, deviceId))
        .limit(1)
    )[0];
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  if (changed || body.data.mode === "denied") {
    await set(
      notifyDesktopHostsAccessChanged$,
      {
        owner,
        deviceId,
        revoked:
          !allowed || (expiresAt !== null && changed?.shortened === true),
      },
      signal,
    );
  }
  if (
    remoteDevices === computerUseHosts &&
    (!allowed || changed?.shortened) &&
    !(await set(
      revokeRemotePipes$,
      and(
        eq(remotePipes.orgId, owner.orgId),
        eq(remotePipes.connectionId, deviceId),
        eq(remotePipes.userId, owner.userId),
      ),
      signal,
    ))
  ) {
    return revocationPending(403);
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
      generation:
        table === computerUseHosts
          ? computerUseHosts.connectionGeneration
          : phoneUseDevices.generation,
      auditEventId: remoteConnectionAuditSql(
        table,
        table === computerUseHosts ? "desktop" : "ios",
        "connection.deleted",
      ).as("audit_event_id"),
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
  if (
    await set(
      requiresService$,
      remoteDevices,
      owner,
      body.data.deviceId,
      signal,
    )
  ) {
    return badRequestMessage(
      "Request approval for a specific computer service",
    );
  }
  signal.throwIfAborted();
  const remoteDeviceFields = connectionFields(remoteDevices);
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
  const ownedApproval = and(
    ownedConnection(remoteDevices, owner, body.data.deviceId),
    ownedThread,
  );
  const db = set(writeDb$);
  const [changed] = await db
    .update(remoteDevices)
    .set({
      accessAllowed: true,
      accessExpiresAt: approvalExpiry,
    })
    .where(
      and(
        ownedApproval,
        or(
          ne(remoteDevices.accessAllowed, true),
          sql`${remoteDevices.accessExpiresAt} IS DISTINCT FROM (${approvalExpiry})`,
        ),
      ),
    )
    .returning({
      ...remoteDeviceFields,
      auditEventId: deviceAudit(
        remoteDevices,
        "device.access_changed",
        threadId,
      ).as("audit_event_id"),
    });
  signal.throwIfAborted();
  const row =
    changed ??
    (
      await db
        .select(remoteDeviceFields)
        .from(remoteDevices)
        .where(ownedApproval)
        .limit(1)
    )[0];
  signal.throwIfAborted();
  if (row) {
    if (changed) {
      await set(
        notifyDesktopHostsAccessChanged$,
        { owner, deviceId: body.data.deviceId, revoked: false },
        signal,
      );
    }
    await Promise.all([
      publishChatThreadDetailChangedSafely(owner.userId, threadId),
      publishRemoteDevicesChangedSafely(owner),
    ]);
    signal.throwIfAborted();
  }
  return row ? { status: 200 as const, body: remoteDeviceView(row) } : missing;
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
    handler: authRoute(ownerAuth, approve$),
  },
];
