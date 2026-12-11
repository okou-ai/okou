import {
  auditEventSql,
  auditDetailsSql,
  remoteConnectionAuditSql,
} from "../services/audit-event-sql";
import { command, computed } from "ccstate";
import {
  remoteDevicesContract,
  type RemoteDeviceConnectionKind,
  type RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  computerUseCommandAuditEvents,
  computerUseCommands,
} from "@okouai/db/schema/computer-use-host";
import { remoteDevices } from "@okouai/db/schema/remote-device";
import {
  and,
  eq,
  exists,
  getTableName,
  isNull,
  ne,
  or,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { array, boolean, number, object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { isForeignKeyViolation, safeSqlStateCode } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$, writeDb$, type Db } from "../external/db";
import {
  publishChatThreadDetailChangedSafely,
  publishComputerUseAccessChangedSafely,
  publishComputerUseAccessRevokedSafely,
  publishPhoneUseDevicesChanged,
  publishRemoteDevicesChangedSafely,
  publishUserSignal,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import { settle } from "../utils";
import {
  ownedRemoteDevice,
  remoteDeviceDestination,
  remoteDeviceMode,
  remoteDeviceMode$,
  remoteDeviceRunActive,
  remoteDeviceStatementTime,
  type RemoteDeviceOwner,
} from "../services/remote-device-access";
import {
  connectionTables,
  readRemoteDeviceDirectory,
  remoteDeviceView,
} from "../services/remote-device-directory";
import type { Capability } from "@okouai/api-contracts/contracts/capabilities";
import { publishRemoteRunnerInvalidation$ } from "../services/remote-runtime-wakeup.service";
import { publishSshRuntimeInvalidation$ } from "../services/ssh-runtime-wakeup.service";
import { publishVncNetworkReferenceChange } from "../services/vnc-connection.service";

function deviceAudit(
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
    threadId,
    details: auditDetailsSql({
      displayName: remoteDevices.displayName,
      allowed: remoteDevices.accessAllowed,
      expiresAt: remoteDevices.accessExpiresAt,
    }),
  });
}
const missing = notFound("Remote device not found");
const remoteDeviceFields = Object.freeze({
  id: remoteDevices.id,
  displayName: remoteDevices.displayName,
  accessAllowed: remoteDevices.accessAllowed,
  accessExpiresAt: remoteDevices.accessExpiresAt,
});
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
  ["ssh", "ssh:read"],
  ["vnc", "vnc:read"],
] as const satisfies readonly (readonly [
  RemoteDeviceConnectionKind,
  Capability,
])[];

const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const owner = get(organizationAuthContext$);
  const devices = await readRemoteDeviceDirectory(
    get(db$),
    owner,
    discoveryCapabilities.map(([kind]) => {
      return kind;
    }),
  );
  signal.throwIfAborted();
  return { status: 200 as const, body: { devices } };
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
    .where(
      and(
        eq(activeAgentRuns.runId, auth.runId),
        active,
        remoteDeviceMode(auth),
      ),
    )
    .limit(1);
  signal.throwIfAborted();
  if (!run?.chatThreadId) {
    return notFound("Remote device discovery is unavailable for this Run");
  }
  const devices = await readRemoteDeviceDirectory(db, auth, kinds, active);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { chatThreadId: run.chatThreadId, devices },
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

const legacyListForRun$ = command(async ({ set }, signal: AbortSignal) => {
  const result = await set(listForRun$, signal);
  signal.throwIfAborted();
  if (result.status !== 200) {
    return result;
  }
  const { chatThreadId, devices } = result.body;
  return {
    status: 200 as const,
    body: { chatThreadId, devices: devices.map(legacyDirectoryItem) },
  };
});

const create$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const body = await get(bodyResultOf(remoteDevicesContract.create));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const enabled = await set(remoteDeviceMode$, owner, signal);
  signal.throwIfAborted();
  if (!enabled) {
    return missing;
  }
  const db = set(writeDb$);
  const { id, displayName } = body.data;
  const [created] = await db
    .insert(remoteDevices)
    .values({ id, displayName, orgId: owner.orgId, userId: owner.userId })
    .onConflictDoNothing({ target: remoteDevices.id })
    .returning({
      ...remoteDeviceFields,
      auditEventId: deviceAudit("device.created").as("audit_event_id"),
    });
  signal.throwIfAborted();
  if (created) {
    await publishRemoteDevicesChangedSafely(owner);
    signal.throwIfAborted();
    return { status: 201 as const, body: remoteDeviceView(created) };
  }
  const [existing] = await db
    .select(remoteDeviceFields)
    .from(remoteDevices)
    .where(ownedRemoteDevice(owner, id));
  signal.throwIfAborted();
  return existing
    ? { status: 200 as const, body: remoteDeviceView(existing) }
    : missing;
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
    .update(remoteDevices)
    .set({ displayName: body.data.displayName })
    .where(ownedRemoteDevice(owner, deviceId))
    .returning({
      ...remoteDeviceFields,
      auditEventId: deviceAudit("device.renamed").as("audit_event_id"),
    });
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  await publishRemoteDevicesChangedSafely(owner);
  signal.throwIfAborted();
  return { status: 200 as const, body: remoteDeviceView(row) };
});

const moveParams$ = pathParamsOf(remoteDevicesContract.moveConnection);
const legacyMoveParams$ = computed((get) => {
  const { deviceId, kind, channelId } = get(
    pathParamsOf(remoteDevicesContract.legacyMove),
  );
  return { deviceId, kind, connectionId: channelId };
});

function moveConnection(params$: typeof moveParams$) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const { deviceId, kind, connectionId } = get(params$);
    const owner = get(organizationAuthContext$);
    const table = connectionTables[kind];
    const result = await settle(
      set(writeDb$)
        .update(table)
        .set({ remoteDeviceId: deviceId })
        .where(
          and(
            eq(table.id, connectionId),
            eq(table.orgId, owner.orgId),
            eq(table.userId, owner.userId),
            remoteDeviceDestination(owner, deviceId),
            kind === "desktop" ? isNull(computerUseHosts.revokedAt) : undefined,
          ),
        )
        .returning({
          id: table.id,
          auditEventId: remoteConnectionAuditSql(
            table,
            kind,
            "connection.moved",
          ).as("audit_event_id"),
        }),
    );
    signal.throwIfAborted();
    if (!result.ok) {
      if (
        isForeignKeyViolation(
          result.error,
          `${getTableName(table)}_remote_device_owner_fk`,
        )
      ) {
        return missing;
      }
      throw result.error;
    }
    if (result.value.length === 0) {
      return missing;
    }
    await publishRemoteDevicesChangedSafely(owner);
    signal.throwIfAborted();
    return { status: 204 as const, body: undefined };
  });
}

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
          eq(computerUseHosts.remoteDeviceId, input.deviceId),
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
        publishComputerUseAccessRevokedSafely(target);
      }
      publishComputerUseAccessChangedSafely(target);
    }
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
  const [changed] = await db
    .update(remoteDevices)
    .set({
      accessAllowed: allowed,
      accessExpiresAt: expiresAt,
    })
    .where(
      and(
        ownedRemoteDevice(owner, deviceId),
        or(
          ne(remoteDevices.accessAllowed, allowed),
          sql`${remoteDevices.accessExpiresAt} IS DISTINCT FROM ${sql.param(expiresAt, remoteDevices.accessExpiresAt)}::timestamp`,
        ),
      ),
    )
    .returning({
      ...remoteDeviceFields,
      auditEventId: deviceAudit("device.access_changed").as("audit_event_id"),
    });
  signal.throwIfAborted();
  const row =
    changed ??
    (
      await db
        .select(remoteDeviceFields)
        .from(remoteDevices)
        .where(ownedRemoteDevice(owner, deviceId))
        .limit(1)
    )[0];
  signal.throwIfAborted();
  if (!row) {
    return missing;
  }
  if (changed || body.data.mode === "denied") {
    await set(
      notifyDesktopHostsAccessChanged$,
      { owner, deviceId, revoked: body.data.mode === "denied" },
      signal,
    );
  }
  await publishRemoteDevicesChangedSafely(owner);
  signal.throwIfAborted();
  return { status: 200 as const, body: remoteDeviceView(row) };
});

const deletionResult = object({
  desktop_changed: boolean(),
  desktop_host_ids: array(uuid()),
  desktop_host_generations: array(number().int()),
  ios_changed: boolean(),
  ssh_ids: array(uuid()),
  vnc_ids: array(uuid()),
});

async function deleteRemoteDeviceRows(
  db: Db,
  owner: RemoteDeviceOwner,
  deviceId: string,
) {
  return parseRawRows(
    deletionResult,
    await db.execute(sql`
    WITH target AS (
      DELETE FROM ${remoteDevices}
      WHERE ${ownedRemoteDevice(owner, deviceId)}
      RETURNING id, ${deviceAudit("device.deleted")} AS audit_event_id
    ), desktop AS (
      DELETE FROM ${connectionTables.desktop}
      WHERE remote_device_id = (SELECT id FROM target)
      RETURNING id, connection_generation, ${remoteConnectionAuditSql(connectionTables.desktop, "desktop", "connection.deleted")} AS audit_event_id
    ), desktop_commands AS (
      DELETE FROM ${computerUseCommands}
      WHERE host_id IN (SELECT id FROM desktop)
      RETURNING id
    ), desktop_audit AS (
      DELETE FROM ${computerUseCommandAuditEvents}
      WHERE EXISTS (SELECT FROM desktop)
        AND org_id = ${owner.orgId} AND user_id = ${owner.userId}
        AND (
          host_id IN (SELECT id FROM desktop)
          OR command_id IN (SELECT id FROM desktop_commands)
        )
    ), ios AS (
      DELETE FROM ${connectionTables.ios}
      WHERE remote_device_id = (SELECT id FROM target)
      RETURNING id, ${remoteConnectionAuditSql(connectionTables.ios, "ios", "connection.deleted")} AS audit_event_id
    ), vnc AS (
      DELETE FROM ${connectionTables.vnc}
      WHERE remote_device_id = (SELECT id FROM target)
      RETURNING id, ${remoteConnectionAuditSql(connectionTables.vnc, "vnc", "connection.deleted")} AS audit_event_id
    ), ssh AS (
      DELETE FROM ${connectionTables.ssh}
      WHERE remote_device_id = (SELECT id FROM target)
      RETURNING id, ${remoteConnectionAuditSql(connectionTables.ssh, "ssh", "connection.deleted")} AS audit_event_id
    )
    SELECT EXISTS (SELECT FROM desktop) AS desktop_changed,
           ARRAY(SELECT id FROM desktop ORDER BY id) AS desktop_host_ids,
           ARRAY(SELECT connection_generation FROM desktop ORDER BY id) AS desktop_host_generations,
           EXISTS (SELECT FROM ios) AS ios_changed,
           ARRAY(SELECT id FROM ssh) AS ssh_ids,
           ARRAY(SELECT id FROM vnc) AS vnc_ids
    FROM target
  `),
  );
}

const deleteDevice$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { deviceId } = get(pathParamsOf(remoteDevicesContract.delete));
  const deleted = await settle(
    deleteRemoteDeviceRows(set(writeDb$), owner, deviceId),
    signal,
  );
  signal.throwIfAborted();
  if (!deleted.ok) {
    if (
      isForeignKeyViolation(deleted.error, "vnc_connections_ssh_owner_fk") ||
      isForeignKeyViolation(deleted.error, "vnc_connections_kdc_ssh_owner_fk")
    ) {
      return conflict(
        "Remove the connection dependency on the other device before deleting this one.",
      );
    }
    if (
      isForeignKeyViolation(deleted.error) ||
      safeSqlStateCode(deleted.error) === "40P01"
    ) {
      return conflict("The device changed. Try deleting it again.");
    }
    throw deleted.error;
  }
  const [result] = deleted.value;
  if (!result) {
    return missing;
  }
  for (let index = 0; index < result.desktop_host_ids.length; index += 1) {
    const hostId = result.desktop_host_ids[index];
    const connectionGeneration = result.desktop_host_generations[index];
    if (hostId !== undefined && connectionGeneration !== undefined) {
      publishComputerUseAccessRevokedSafely({
        userId: owner.userId,
        orgId: owner.orgId,
        hostId,
        connectionGeneration,
      });
    }
  }
  await Promise.all([
    publishRemoteDevicesChangedSafely(owner),
    result.desktop_changed &&
      publishUserSignal([owner.userId], "computerUseHostsChanged"),
    result.ios_changed && publishPhoneUseDevicesChanged(owner),
    result.ssh_ids.length > 0 &&
      set(publishSshRuntimeInvalidation$, {
        ...owner,
        connectionIds: result.ssh_ids,
      }),
    set(
      publishRemoteRunnerInvalidation$,
      { ...owner, connectionIds: result.vnc_ids },
      "vnc",
    ),
    result.vnc_ids.length > 0 && publishVncNetworkReferenceChange(owner),
  ]);
  signal.throwIfAborted();
  return { status: 204 as const, body: undefined };
});

const approve$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = get(organizationAuthContext$);
  const { threadId } = get(pathParamsOf(remoteDevicesContract.approve));
  const body = await get(bodyResultOf(remoteDevicesContract.approve));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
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
  const ownedApproval = and(
    ownedRemoteDevice(owner, body.data.deviceId),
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
      auditEventId: deviceAudit("device.access_changed", threadId).as(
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
    route: remoteDevicesContract.legacyListForRun,
    handler: authRoute(runAuth, legacyListForRun$),
  },
  {
    route: remoteDevicesContract.create,
    handler: authRoute(ownerAuth, create$),
  },
  {
    route: remoteDevicesContract.rename,
    handler: authRoute(ownerAuth, renameDevice$),
  },
  {
    route: remoteDevicesContract.moveConnection,
    handler: authRoute(ownerAuth, moveConnection(moveParams$)),
  },
  {
    route: remoteDevicesContract.legacyMove,
    handler: authRoute(ownerAuth, moveConnection(legacyMoveParams$)),
  },
  {
    route: remoteDevicesContract.setAccess,
    handler: authRoute(ownerAuth, setAccess$),
  },
  {
    route: remoteDevicesContract.delete,
    handler: authRoute(ownerAuth, deleteDevice$),
  },
  {
    route: remoteDevicesContract.approve,
    handler: authRoute(ownerAuth, approve$),
  },
];
