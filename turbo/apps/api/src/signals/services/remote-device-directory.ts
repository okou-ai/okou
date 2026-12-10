import {
  remoteDeviceConnectionKindSchema,
  type RemoteDevice,
  type RemoteDeviceConnectionKind,
  type RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { sshConnections } from "@okouai/db/runtime/ssh-connection";
import { phoneUseDevices } from "@okouai/db/schema/phone-use";
import { remoteDevices } from "@okouai/db/schema/remote-device";
import { vncConnections } from "@okouai/db/schema/vnc-connection";
import { and, asc, eq, isNull, sql, type SQL } from "drizzle-orm";
import { unionAll } from "drizzle-orm/pg-core";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  zodEnumDriverValueDecoder,
} from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import type { ReadonlyDb } from "../external/db";
import {
  remoteDeviceMode,
  type RemoteDeviceOwner,
} from "./remote-device-access";

const remoteDeviceFields = Object.freeze({
  id: remoteDevices.id,
  displayName: remoteDevices.displayName,
  accessAllowed: remoteDevices.accessAllowed,
  accessExpiresAt: remoteDevices.accessExpiresAt,
});

export const connectionTables = Object.freeze({
  desktop: computerUseHosts,
  ios: phoneUseDevices,
  ssh: sshConnections,
  vnc: vncConnections,
});

function ownedDevices(owner: RemoteDeviceOwner) {
  return and(
    eq(remoteDevices.orgId, owner.orgId),
    eq(remoteDevices.userId, owner.userId),
    remoteDeviceMode(owner),
  );
}

export function remoteDeviceView(
  row: Pick<typeof remoteDevices.$inferSelect, keyof typeof remoteDeviceFields>,
  now: Date = nowDate(),
): RemoteDevice {
  const expired =
    row.accessExpiresAt !== null &&
    row.accessExpiresAt.getTime() <= now.getTime();
  return {
    ...row,
    accessAllowed: row.accessAllowed && !expired,
    accessExpiresAt: expired
      ? null
      : (row.accessExpiresAt?.toISOString() ?? null),
  };
}

const kindDecoder = zodEnumDriverValueDecoder(remoteDeviceConnectionKindSchema);
const timestampDecoder = nullableDriverValueDecoder(
  computerUseHosts.lastSeenAt,
);
const idDecoder = nullableDriverValueDecoder(pgTextDecoder);

function connectionQuery(
  db: ReadonlyDb,
  kind: RemoteDeviceConnectionKind,
  owner: RemoteDeviceOwner,
) {
  const connection = connectionTables[kind];
  const lastSeenAt =
    kind === "desktop"
      ? computerUseHosts.lastSeenAt
      : kind === "ios"
        ? phoneUseDevices.lastSeenAt
        : sql`NULL::timestamp`;
  const sshId =
    kind === "vnc" ? vncConnections.sshConnectionId : sql`NULL::uuid`;
  const kdcId =
    kind === "vnc" ? vncConnections.kdcSshConnectionId : sql`NULL::uuid`;
  return db
    .select({
      id: connection.id,
      deviceId: connection.remoteDeviceId,
      displayName: connection.displayName,
      kind: sql`${kind}::text`.mapWith(kindDecoder).as("kind"),
      lastSeenAt: sql`${lastSeenAt}`
        .mapWith(timestampDecoder)
        .as("last_seen_at"),
      sshId: sql`${sshId}`.mapWith(idDecoder).as("ssh_id"),
      kdcId: sql`${kdcId}`.mapWith(idDecoder).as("kdc_id"),
    })
    .from(connection)
    .where(
      and(
        eq(connection.orgId, owner.orgId),
        eq(connection.userId, owner.userId),
        kind === "desktop" ? isNull(computerUseHosts.revokedAt) : undefined,
      ),
    );
}

export async function readRemoteDeviceDirectory(
  db: ReadonlyDb,
  owner: RemoteDeviceOwner,
  kinds: readonly RemoteDeviceConnectionKind[],
  runActive?: SQL,
): Promise<RemoteDeviceDirectoryItem[]> {
  const [first, second, ...rest] = kinds;
  if (first === undefined) {
    return [];
  }
  const firstConnection = connectionQuery(db, first, owner);
  const connections = (
    second === undefined
      ? firstConnection
      : unionAll(
          firstConnection,
          connectionQuery(db, second, owner),
          ...rest.map((kind) => {
            return connectionQuery(db, kind, owner);
          }),
        )
  ).as("remote_device_connections");
  const directory = db
    .select({
      device: remoteDeviceFields,
      connection: {
        id: connections.id,
        kind: connections.kind,
        displayName: connections.displayName,
        lastSeenAt: connections.lastSeenAt,
        sshId: connections.sshId,
        kdcId: connections.kdcId,
      },
    })
    .from(remoteDevices);
  const matchingDevice = eq(remoteDevices.id, connections.deviceId);
  const rows = await (
    runActive === undefined
      ? directory.leftJoin(connections, matchingDevice)
      : directory.innerJoin(connections, matchingDevice)
  )
    .where(and(ownedDevices(owner), runActive))
    .orderBy(
      asc(remoteDevices.displayName),
      asc(remoteDevices.id),
      asc(connections.kind),
      asc(connections.displayName),
      asc(connections.id),
    );
  const now = nowDate();
  const devices = new Map<string, RemoteDeviceDirectoryItem>();
  for (const row of rows) {
    const device = devices.get(row.device.id) ?? {
      ...remoteDeviceView(row.device, now),
      connections: [],
    };
    if (row.connection) {
      const { id, kind, displayName, lastSeenAt, sshId, kdcId } =
        row.connection;
      const sshDependencyIds = [...new Set([sshId, kdcId])].filter(
        (dependency) => {
          return dependency !== null;
        },
      );
      device.connections.push({
        id,
        kind,
        displayName,
        lastSeenAt: lastSeenAt?.toISOString() ?? null,
        sshDependencyIds,
      });
    }
    devices.set(device.id, device);
  }
  return [...devices.values()];
}
