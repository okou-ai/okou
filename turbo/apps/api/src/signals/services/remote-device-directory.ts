import { servicePermissionsEnabled$ } from "./remote-service-feature";
import { remoteServiceGrants } from "@okouai/db/schema/remote-service-grant";
import { servicePolicies } from "./remote-service-access";
import type {
  RemoteDevice,
  RemoteDeviceConnectionKind,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { phoneUseDevices } from "@okouai/db/runtime/phone-use";
import { and, eq, isNull, type SQL } from "drizzle-orm";
import { supportsScreenSharing } from "./computer-use.service";
import { NODE_TUNNEL_CAPABILITY } from "@okouai/api-contracts/contracts/node-tunnel";
import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { db$ } from "../external/db";
import type { RemoteDeviceOwner } from "./remote-device-access";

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
  );
}

export const resolveTarget$ = command(
  async (
    { get },
    owner: RemoteDeviceOwner,
    id: string,
    signal: AbortSignal,
  ) => {
    const [phone] = await get(db$)
      .select({ id: phoneUseDevices.id })
      .from(phoneUseDevices)
      .where(ownedConnection(phoneUseDevices, owner, id));
    signal.throwIfAborted();
    return phone ? phoneUseDevices : computerUseHosts;
  },
);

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
export const readRemoteDeviceDirectory$ = command(
  async (
    { get },
    owner: RemoteDeviceOwner,
    kinds: readonly RemoteDeviceConnectionKind[],
    runActive: SQL | undefined,
    signal: AbortSignal,
  ): Promise<RemoteDeviceDirectoryItem[]> => {
    const db = get(db$);
    const devices: RemoteDeviceDirectoryItem[] = [];
    const enabled =
      kinds.includes("desktop") && (await get(servicePermissionsEnabled$));
    signal.throwIfAborted();
    const grants = kinds.includes("desktop")
      ? await db
          .select({ grant: remoteServiceGrants })
          .from(remoteServiceGrants)
          .innerJoin(
            computerUseHosts,
            eq(computerUseHosts.id, remoteServiceGrants.connectionId),
          )
          .where(and(ownedConnection(computerUseHosts, owner), runActive))
      : [];
    signal.throwIfAborted();
    const byHost = new Map<
      string,
      (typeof remoteServiceGrants.$inferSelect)[]
    >();
    for (const { grant } of grants) {
      const entries = byHost.get(grant.connectionId) ?? [];
      entries.push(grant);
      byHost.set(grant.connectionId, entries);
    }
    for (const kind of kinds) {
      const table = kind === "desktop" ? computerUseHosts : phoneUseDevices;
      const rows = await db
        .select({
          ...connectionFields(table),
          lastSeenAt: table.lastSeenAt,
          ...(table === computerUseHosts
            ? {
                sessionId: computerUseHosts.sessionId,
                appVersion: computerUseHosts.appVersion,
                capabilities: computerUseHosts.supportedCapabilities,
              }
            : {}),
        })
        .from(table)
        .where(and(ownedConnection(table, owner), runActive));
      signal.throwIfAborted();
      for (const { lastSeenAt, ...row } of rows) {
        const supported = row.capabilities?.includes(NODE_TUNNEL_CAPABILITY);
        const supportsRemoteDesktop = Boolean(
          row.sessionId &&
          row.appVersion &&
          supportsScreenSharing(row.sessionId, row.appVersion) &&
          supported,
        );
        const saved = byHost.get(row.id);
        const services =
          kind === "desktop" && (enabled || saved)
            ? supported
              ? servicePolicies(
                  supportsRemoteDesktop,
                  saved ?? [],
                  row,
                  nowDate(),
                )
              : []
            : undefined;
        devices.push({
          ...remoteDeviceView(row),
          ...(services
            ? {
                services,
                accessAllowed: services.some((policy) => {
                  return policy.action === "allow";
                }),
                accessExpiresAt: null,
              }
            : {}),
          connections: [
            {
              id: row.id,
              displayName: row.displayName,
              kind,
              lastSeenAt: lastSeenAt.toISOString(),
              supportsRemoteDesktop,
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
  },
);
