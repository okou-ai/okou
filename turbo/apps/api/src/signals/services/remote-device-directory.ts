import { sharedConnection } from "./remote-audience";
import {
  remoteShares,
  remoteMemberGrants,
} from "@okouai/db/schema/remote-sharing";
import { audience, mayUseSharedHost$ } from "./remote-sharing";
import { isNodeHostSessionId } from "./computer-use-host-auth.service";
import { remoteServiceGrants } from "@okouai/db/schema/remote-service-grant";
import { servicePolicies } from "./remote-service-access";
import {
  REMOTE_SHARE_CAPABILITY,
  REMOTE_UPDATE_CAPABILITY,
  type RemoteDevice,
  type RemoteServicePolicy,
  type RemoteDeviceConnectionKind,
  type RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { phoneUseDevices } from "@okouai/db/runtime/phone-use";
import { and, eq, isNull, type SQL } from "drizzle-orm";
import { HTTPException } from "hono/http-exception";
import { settle } from "../utils";
import {
  computerUseHostAvailability$,
  hostAvailabilityFields,
} from "./computer-use.service";
import {
  supportsServiceSessions,
  NODE_SCREEN_CAPABILITY,
  NODE_RESOURCES_CAPABILITY,
  NODE_TERMINAL_CAPABILITY,
  NODE_TUNNEL_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { db$ } from "../external/db";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { isTunnelV3Enabled } from "./iroh-transport";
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
): RemoteDevice {
  const expired =
    row.accessExpiresAt !== null &&
    row.accessExpiresAt.getTime() <= nowDate().getTime();
  return {
    id: row.id,
    displayName: row.displayName,
    accessAllowed: row.accessAllowed && !expired,
    accessExpiresAt: expired
      ? null
      : (row.accessExpiresAt?.toISOString() ?? null),
  };
}

const sharedDevices$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    runActive: SQL | undefined,
    tunnelV3Enabled: boolean,
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const devices: RemoteDeviceDirectoryItem[] = [];
    const shared = await db
      .select({
        id: computerUseHosts.id,
        displayName: computerUseHosts.displayName,
        lastSeenAt: computerUseHosts.lastSeenAt,
        capabilities: computerUseHosts.supportedCapabilities,
        appVersion: computerUseHosts.appVersion,
        grant: remoteMemberGrants,
      })
      .from(computerUseHosts)
      .leftJoin(
        remoteMemberGrants,
        and(
          eq(remoteMemberGrants.connectionId, computerUseHosts.id),
          eq(remoteMemberGrants.userId, owner.userId),
        ),
      )
      .where(and(sharedConnection(owner), runActive));
    signal.throwIfAborted();
    if (shared.length && (await set(mayUseSharedHost$, owner, signal))) {
      const groups = new Map<string, typeof shared>();
      for (const row of shared) {
        const group = groups.get(row.id) ?? [];
        group.push(row);
        groups.set(row.id, group);
      }
      for (const group of groups.values()) {
        const host = group[0];
        if (!host) {
          continue;
        }
        const services = servicePolicies(
          false,
          group.flatMap((item) => {
            return item.grant ? [item.grant] : [];
          }),
          { accessAllowed: false, accessExpiresAt: null },
          nowDate(),
        );
        devices.push({
          id: host.id,
          displayName: host.displayName,
          sharedWithMe: true,
          ...(supportsServiceSessions(host.capabilities)
            ? { serviceSessions: true }
            : {}),
          ...(!runActive ? softwareFields(host.appVersion, true, false) : {}),
          ...(!runActive
            ? browserFeatures(host.capabilities, tunnelV3Enabled)
            : {}),
          managed: true,
          services,
          accessAllowed: services.some((policy) => {
            return policy.action === "allow";
          }),
          accessExpiresAt: null,
          connections: [
            {
              id: host.id,
              displayName: host.displayName,
              kind: "desktop",
              lastSeenAt: host.lastSeenAt.toISOString(),
              supportsRemoteDesktop:
                !runActive &&
                host.capabilities.includes(NODE_TUNNEL_CAPABILITY) &&
                host.capabilities.includes(NODE_SCREEN_CAPABILITY),
              ...terminalFeatures(host.capabilities, runActive),
              sshDependencyIds: [],
            },
          ],
        });
      }
    }
    return devices;
  },
);

function terminalFeatures(
  capabilities: readonly string[] | undefined,
  runActive: SQL | undefined,
) {
  return !runActive &&
    capabilities?.includes(NODE_TUNNEL_CAPABILITY) &&
    capabilities.includes(NODE_TERMINAL_CAPABILITY)
    ? { supportsTerminal: true }
    : {};
}

function browserFeatures(
  capabilities: readonly string[] | undefined,
  tunnelV3Enabled: boolean,
): Pick<
  RemoteDeviceDirectoryItem,
  | "ownerAccess"
  | "desktopUpdateRequired"
  | "supportsResources"
  | "supportsTunnelV3"
> {
  if (!capabilities?.includes(NODE_TUNNEL_CAPABILITY)) {
    return {};
  }
  const outdatedScreen =
    capabilities.includes("node.screen.v1") &&
    !capabilities.includes(NODE_SCREEN_CAPABILITY);
  return {
    ownerAccess: true,
    ...(outdatedScreen ? { desktopUpdateRequired: true } : {}),
    supportsResources: capabilities.includes(NODE_RESOURCES_CAPABILITY),
    ...(tunnelV3Enabled && capabilities.includes(NODE_TUNNEL_V3_CAPABILITY)
      ? { supportsTunnelV3: true }
      : {}),
  };
}

function commonPolicy(services: readonly RemoteServicePolicy[]) {
  const first = services[0];
  return first &&
    services.every((policy) => {
      return (
        policy.action === first.action && policy.expiresAt === first.expiresAt
      );
    })
    ? first
    : undefined;
}

function directoryAccess(
  services: RemoteServicePolicy[] | undefined,
  batch: boolean,
) {
  if (!services) {
    return {};
  }
  const uniform = batch && commonPolicy(services);
  return {
    services,
    ...(batch && services.length ? { batchAccess: true } : {}),
    // Old Web, Desktop and Runner clients read the first policy as the whole
    // device. Retire this projection after client floors and Runner drain.
    ...(uniform ? { unifiedAccess: true } : {}),
    accessAllowed: services.some((item) => {
      return item.action === "allow";
    }),
    accessExpiresAt: uniform ? uniform.expiresAt : null,
  };
}

function softwareFields(
  version: string | undefined,
  node: boolean | string | null | undefined,
  supportsRemoteUpdate: boolean,
): Pick<RemoteDeviceDirectoryItem, "software"> {
  if (!version || typeof node !== "boolean") {
    return {};
  }
  return {
    software: {
      product: node ? "node" : "desktop",
      version,
      supportsRemoteUpdate,
    },
  };
}

function directoryDevice(
  row: Pick<
    typeof computerUseHosts.$inferSelect,
    "id" | "displayName" | "accessAllowed" | "accessExpiresAt"
  > & {
    sessionId?: string | null;
    appVersion?: string;
    capabilities?: readonly string[];
  },
  lastSeenAt: Date,
  kind: RemoteDeviceConnectionKind,
  {
    runActive,
    includeDetails,
    includeSoftware,
    tunnelV3Enabled,
    saved,
    share,
  }: {
    runActive: SQL | undefined;
    includeDetails: boolean;
    includeSoftware: boolean;
    tunnelV3Enabled: boolean;
    saved: (typeof remoteServiceGrants.$inferSelect)[] | undefined;
    share: typeof remoteShares.$inferSelect | undefined;
  },
): RemoteDeviceDirectoryItem {
  const supported = row.capabilities?.includes(NODE_TUNNEL_CAPABILITY);
  const supportsRemoteDesktop =
    supported === true &&
    row.capabilities?.includes(NODE_SCREEN_CAPABILITY) === true;
  const node = row.sessionId && isNodeHostSessionId(row.sessionId);
  const managed = node && row.capabilities?.includes(REMOTE_SHARE_CAPABILITY);
  const features = browserFeatures(row.capabilities, tunnelV3Enabled);
  const batch = node === false;
  const services =
    kind === "desktop"
      ? supported
        ? servicePolicies(supportsRemoteDesktop, saved ?? [], row, nowDate(), {
            resources: features.supportsResources,
          })
        : []
      : undefined;
  return {
    ...remoteDeviceView(row),
    ...(supportsServiceSessions(row.capabilities)
      ? { serviceSessions: true }
      : {}),
    ...(!runActive ? features : {}),
    ...(includeDetails && includeSoftware
      ? softwareFields(
          row.appVersion,
          node,
          row.capabilities?.includes(REMOTE_UPDATE_CAPABILITY) === true,
        )
      : {}),
    ...(managed ? { managed: true as const } : {}),
    ...(includeDetails && (managed || share)
      ? { sharing: audience(share ?? null) }
      : {}),
    ...directoryAccess(services, batch),
    connections: [
      {
        id: row.id,
        displayName: row.displayName,
        kind,
        lastSeenAt: lastSeenAt.toISOString(),
        supportsRemoteDesktop,
        ...terminalFeatures(row.capabilities, runActive),
        sshDependencyIds: [],
      },
    ],
  };
}

function directoryFields(table: Connection, includeStatus: boolean) {
  return {
    ...connectionFields(table),
    lastSeenAt: table.lastSeenAt,
    ...(table === computerUseHosts
      ? {
          sessionId: table.sessionId,
          appVersion: table.appVersion,
          capabilities: table.supportedCapabilities,
          ...(includeStatus ? { host: hostAvailabilityFields } : {}),
        }
      : {}),
  };
}

// Keep the installed clients' directory envelope until their compatibility floors advance.
export const readRemoteDeviceDirectory$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    kinds: readonly RemoteDeviceConnectionKind[],
    run:
      { active: SQL; inspect?: string; includeSoftware: boolean } | undefined,
    signal: AbortSignal,
  ): Promise<RemoteDeviceDirectoryItem[]> => {
    const { active: runActive, inspect } = run ?? {};
    const db = get(db$);
    const devices: RemoteDeviceDirectoryItem[] = [];
    signal.throwIfAborted();
    const featureFlags = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    signal.throwIfAborted();
    const tunnelV3Enabled = isTunnelV3Enabled(featureFlags);
    const includeComputers = kinds.includes("desktop");
    const ownedShares = includeComputers
      ? await db
          .select({ share: remoteShares })
          .from(remoteShares)
          .innerJoin(
            computerUseHosts,
            eq(computerUseHosts.id, remoteShares.connectionId),
          )
          .where(and(ownedConnection(computerUseHosts, owner), runActive))
      : [];
    const audiences = new Map(
      ownedShares.map(({ share }) => {
        return [share.connectionId, share];
      }),
    );
    const grants = includeComputers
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
    const includeStatus = inspect !== undefined;
    for (const kind of kinds) {
      const table = kind === "desktop" ? computerUseHosts : phoneUseDevices;
      const rows = await db
        .select(directoryFields(table, includeStatus))
        .from(table)
        .where(and(ownedConnection(table, owner), runActive));
      signal.throwIfAborted();
      for (const { lastSeenAt, host, ...row } of rows) {
        const requested = inspect === "all" || inspect === row.id;
        const device = directoryDevice(row, lastSeenAt, kind, {
          runActive,
          includeDetails: !run || (requested && kind === "desktop"),
          includeSoftware: run ? run.includeSoftware : true,
          tunnelV3Enabled,
          saved: byHost.get(row.id),
          share: audiences.get(row.id),
        });
        // Each availability check revalidates host authority through the database.
        if (requested && host) {
          const result = await settle(
            set(computerUseHostAvailability$, host, nowDate(), signal),
            signal,
          );
          signal.throwIfAborted();
          // An unavailable presence provider must not make a host look offline.
          if (result.ok) {
            devices.push({
              ...device,
              status: result.value.online ? "online" : "offline",
              ablyLatencyMs: result.value.ablyLatencyMs,
            });
          } else if (
            result.error instanceof HTTPException &&
            result.error.status === 503
          ) {
            devices.push(device);
          } else {
            throw result.error;
          }
        } else {
          devices.push(device);
        }
      }
    }
    if (includeComputers) {
      devices.push(
        ...(await set(
          sharedDevices$,
          owner,
          runActive,
          tunnelV3Enabled,
          signal,
        )),
      );
      signal.throwIfAborted();
    }
    return devices.sort((a, b) => {
      return (
        a.displayName.localeCompare(b.displayName) || a.id.localeCompare(b.id)
      );
    });
  },
);
