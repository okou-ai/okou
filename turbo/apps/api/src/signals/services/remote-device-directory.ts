import type {
  RemoteDevice,
  RemoteDeviceConnectionKind,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { phoneUseDevices } from "@okouai/db/runtime/phone-use";
import { and, eq, isNull, type SQL } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import type { ReadonlyDb } from "../external/db";
import {
  remoteDeviceMode,
  type RemoteDeviceOwner,
} from "./remote-device-access";

export type Connection = typeof computerUseHosts | typeof phoneUseDevices;

export function connectionFields(table: Connection) {
  return {
    id: table.id,
    displayName: table.displayName,
    accessAllowed: table.accessAllowed,
    accessExpiresAt: table.accessExpiresAt,
  };
}
export function ownedConnection(
  table: Connection,
  owner: RemoteDeviceOwner,
  id?: string,
) {
  return and(
    eq(table.orgId, owner.orgId),
    eq(table.userId, owner.userId),
    id ? eq(table.id, id) : undefined,
    table === computerUseHosts ? isNull(computerUseHosts.revokedAt) : undefined,
    remoteDeviceMode(owner),
  );
}

export async function resolveTarget(
  db: ReadonlyDb,
  owner: RemoteDeviceOwner,
  id: string,
) {
  const [phone] = await db
    .select({ id: phoneUseDevices.id })
    .from(phoneUseDevices)
    .where(ownedConnection(phoneUseDevices, owner, id));
  return phone ? phoneUseDevices : computerUseHosts;
}

export function remoteDeviceView(
  row: Pick<
    typeof computerUseHosts.$inferSelect,
    keyof ReturnType<typeof connectionFields>
  >,
  now: Date = nowDate(),
): RemoteDevice {
  const expired =
    row.accessExpiresAt !== null &&
    row.accessExpiresAt.getTime() <= now.getTime();
  return {
    id: row.id,
    displayName: row.displayName,
    accessAllowed: row.accessAllowed && !expired,
    accessExpiresAt: expired
      ? null
      : (row.accessExpiresAt?.toISOString() ?? null),
  };
}

// Keep the installed clients' directory envelope until their compatibility floors advance.
export async function readRemoteDeviceDirectory(
  db: ReadonlyDb,
  owner: RemoteDeviceOwner,
  kinds: readonly RemoteDeviceConnectionKind[],
  runActive?: SQL,
): Promise<RemoteDeviceDirectoryItem[]> {
  const devices: RemoteDeviceDirectoryItem[] = [];
  for (const kind of kinds) {
    if (kind !== "desktop" && kind !== "ios") {
      continue;
    }
    const table = kind === "desktop" ? computerUseHosts : phoneUseDevices;
    const rows = await db
      .select({ ...connectionFields(table), lastSeenAt: table.lastSeenAt })
      .from(table)
      .where(and(ownedConnection(table, owner), runActive));
    for (const { lastSeenAt, ...row } of rows) {
      devices.push({
        ...remoteDeviceView(row),
        connections: [
          {
            id: row.id,
            displayName: row.displayName,
            kind,
            lastSeenAt: lastSeenAt.toISOString(),
            sshDependencyIds: [],
          },
        ],
      });
    }
  }
  return devices.sort((a, b) => {
    return (
      a.displayName.localeCompare(b.displayName) || a.id.localeCompare(b.id)
    );
  });
}
