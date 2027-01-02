import {
  connectionFields,
  ownedConnection,
  type RemoteDeviceOwner,
} from "./remote-device-access";
import { sharedConnection } from "./remote-audience";
import {
  remoteShares,
  remoteMemberGrants,
} from "@okouai/db/schema/remote-sharing";
import { audience, mayUseSharedHost$ } from "./remote-sharing";
import { remoteServiceGrants } from "@okouai/db/schema/remote-service-grant";
import { servicePolicies } from "./remote-service-access";
import {
  REMOTE_SHARE_CAPABILITY,
  REMOTE_UPDATE_CAPABILITY,
  type RemoteDevice,
  type RemoteServicePolicy,
  type RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import {
  auditEvents,
  successfulComputerAccess,
} from "@okouai/db/schema/audit-event";
import { and, desc, eq, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { HTTPException } from "hono/http-exception";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { settle } from "../utils";
import {
  computerUseHostAvailability$,
  hostAvailabilityFields,
  requiredHostUpgrade,
} from "./computer-use.service";
import { computerUseHostRealtime } from "../external/realtime";
import { registeredEndpointSql } from "./computer-use-endpoint";
import type { ComputerUseHostKind } from "@okouai/api-contracts/contracts/computer-use";
import {
  NODE_SCREEN_CAPABILITY,
  NODE_RESOURCES_CAPABILITY,
  NODE_TERMINAL_CAPABILITY,
  NODE_AGENT_PTY_CAPABILITY,
  NODE_CHROME_CAPABILITY,
  supportsTunnelV3,
  supportsV3ServiceSessions,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { db$ } from "../external/db";

export interface RemoteDeviceBrowserViewers {
  readonly desktop: boolean;
  readonly terminal: boolean;
}

export interface RemoteDirectoryDeviceEntry {
  readonly device: RemoteDirectoryDevice;
  readonly viewers: RemoteDeviceBrowserViewers;
}

function browserViewerCapabilities(
  capabilities: readonly string[],
  hostKind: ComputerUseHostKind,
): RemoteDeviceBrowserViewers {
  if (
    hostKind === "android" ||
    !supportsV3ServiceSessions(capabilities, hostKind)
  ) {
    return { desktop: false, terminal: false };
  }
  return {
    desktop: capabilities.includes(NODE_SCREEN_CAPABILITY),
    terminal: capabilities.includes(NODE_TERMINAL_CAPABILITY),
  };
}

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

// Use a bounded index lookup per row in the existing directory queries.
// On shared hosts, look up the viewer's history, never the host owner's.
function accessFields(viewer: RemoteDeviceOwner, agentGuard: SQL | undefined) {
  const latest = new QueryBuilder()
    .select({ at: auditEvents.occurredAt })
    .from(auditEvents)
    .where(
      and(
        eq(auditEvents.orgId, viewer.orgId),
        eq(auditEvents.userId, viewer.userId),
        eq(auditEvents.deviceId, computerUseHosts.id),
        successfulComputerAccess(auditEvents),
      ),
    )
    .orderBy(sql`${desc(auditEvents.occurredAt)} NULLS LAST`)
    .limit(1);
  return {
    ...(!agentGuard && {
      lastAccessedAt: sql`(${latest})`.mapWith(
        nullableDriverValueDecoder(auditEvents.occurredAt),
      ),
    }),
  };
}

const inspection$ = command(
  async (
    { set },
    host: Pick<
      typeof computerUseHosts.$inferSelect,
      keyof typeof hostAvailabilityFields
    >,
    signal: AbortSignal,
  ) => {
    const result = await settle(
      set(computerUseHostAvailability$, host, signal),
      signal,
    );
    signal.throwIfAborted();
    if (result.ok) {
      return {
        status: result.value.online
          ? ("online" as const)
          : ("offline" as const),
        ablyLatencyMs: result.value.ablyLatencyMs,
      };
    }
    // An unavailable presence provider must not make a host look offline.
    if (result.error instanceof HTTPException && result.error.status === 503) {
      return {};
    }
    throw result.error;
  },
);

const sharedDevices$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    agentGuard: SQL | undefined,
    signal: AbortSignal,
    dialer: boolean,
  ) => {
    const db = get(db$);
    const devices: RemoteDirectoryDeviceEntry[] = [];
    const shared = await db
      .select({
        id: computerUseHosts.id,
        displayName: computerUseHosts.displayName,
        lastSeenAt: computerUseHosts.lastSeenAt,
        capabilities: computerUseHosts.supportedCapabilities,
        appVersion: computerUseHosts.appVersion,
        grant: remoteMemberGrants,
        ...accessFields(owner, agentGuard),
        ...(dialer ? { host: hostAvailabilityFields } : {}),
      })
      .from(computerUseHosts)
      .leftJoin(
        remoteMemberGrants,
        and(
          eq(remoteMemberGrants.deviceId, computerUseHosts.id),
          eq(remoteMemberGrants.userId, owner.userId),
        ),
      )
      .where(and(sharedConnection(owner), agentGuard));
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
        const status = host.host
          ? await set(inspection$, host.host, signal)
          : {};
        devices.push({
          device: {
            ...status,
            id: host.id,
            displayName: host.displayName,
            sharedWithMe: true,
            lastAccessedAt: host.lastAccessedAt?.toISOString(),
            ...sessionFeatures(host.capabilities, "standalone"),
            ...(!agentGuard
              ? softwareFields(host.appVersion, "standalone", false)
              : {}),
            ...(!agentGuard ? browserFeatures(host.capabilities) : {}),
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
                kind: "standalone",
                lastSeenAt: host.lastSeenAt.toISOString(),
                supportsRemoteDesktop:
                  !agentGuard &&
                  supportsTunnelV3(host.capabilities) &&
                  host.capabilities.includes(NODE_SCREEN_CAPABILITY),
                ...terminalFeatures(host.capabilities, agentGuard, dialer),
              },
            ],
          },
          viewers: browserViewerCapabilities(host.capabilities, "standalone"),
        });
      }
    }
    return devices;
  },
);

function sessionFeatures(
  capabilities: readonly string[],
  hostKind: ComputerUseHostKind,
) {
  return {
    supportsTunnelV3: supportsTunnelV3(capabilities),
    serviceSessions: supportsV3ServiceSessions(capabilities, hostKind),
  };
}

// Installed clients use these booleans to offer an entry point. They
// describe which requests may be attempted, never the host's installed tools.
function terminalFeatures(
  capabilities: readonly string[],
  agentGuard: SQL | undefined,
  dialer = false,
) {
  return (!agentGuard ||
    (dialer && capabilities.includes(NODE_AGENT_PTY_CAPABILITY))) &&
    supportsTunnelV3(capabilities) &&
    capabilities.includes(NODE_TERMINAL_CAPABILITY)
    ? {
        supportsTerminal: true,
        supportsAgent: true,
      }
    : {};
}

function browserFeatures(
  capabilities: readonly string[],
): Pick<RemoteDirectoryDevice, "ownerAccess" | "supportsResources"> {
  if (!supportsTunnelV3(capabilities)) {
    return {};
  }
  return {
    ownerAccess: true,
    supportsResources: capabilities.includes(NODE_RESOURCES_CAPABILITY),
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

function directoryAccess(services: RemoteServicePolicy[], batch: boolean) {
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
  version: string,
  hostKind: Exclude<ComputerUseHostKind, "android">,
  supportsRemoteUpdate: boolean,
): Pick<RemoteDirectoryDevice, "software"> {
  if (!version) {
    return {};
  }
  return {
    software: {
      product: hostKind === "standalone" ? "node" : "desktop",
      version,
      supportsRemoteUpdate,
    },
  };
}

function connectionPresence(
  owner: RemoteDeviceOwner,
  row: {
    id: string;
    hostKind: ComputerUseHostKind;
    appVersion: string;
    capabilities: readonly string[];
    endpointId: string | null;
    hostStatus: typeof computerUseHosts.$inferSelect.status;
    sessionId: string | null;
  },
  agentGuard: SQL | undefined,
) {
  if (agentGuard) {
    return undefined;
  }
  if (
    !row.endpointId ||
    !row.sessionId ||
    row.hostStatus !== "online" ||
    !supportsTunnelV3(row.capabilities) ||
    requiredHostUpgrade({
      appVersion: row.appVersion,
      hostKind: row.hostKind,
    })
  ) {
    return null;
  }
  return computerUseHostRealtime({
    ...owner,
    deviceId: row.id,
    hostKind: row.hostKind,
    endpointId: row.endpointId,
  });
}

function androidDirectoryDevice(
  row: Pick<
    typeof computerUseHosts.$inferSelect,
    "id" | "displayName" | "hostKind"
  > & {
    capabilities: readonly string[];
  },
  saved: (typeof remoteServiceGrants.$inferSelect)[] | undefined,
  connection: RemoteDirectoryDevice["connections"][number],
): RemoteDirectoryDevice {
  const services = servicePolicies(
    false,
    saved ?? [],
    { accessAllowed: false, accessExpiresAt: null },
    nowDate(),
  );
  return {
    id: row.id,
    displayName: row.displayName,
    ...sessionFeatures(row.capabilities, row.hostKind),
    ...directoryAccess(services, false),
    connections: [connection],
  };
}

function directoryDevice(
  owner: RemoteDeviceOwner,
  row: Pick<
    typeof computerUseHosts.$inferSelect,
    "id" | "displayName" | "accessAllowed" | "accessExpiresAt" | "hostKind"
  > & {
    appVersion: string;
    permissions: typeof computerUseHosts.$inferSelect.permissions;
    capabilities: readonly string[];
    endpointId: string | null;
    hostStatus: typeof computerUseHosts.$inferSelect.status;
    sessionId: string | null;
  },
  lastSeenAt: Date,
  {
    agentGuard,
    dialer,
    includeDetails,
    includeSoftware,
    saved,
    share,
  }: {
    agentGuard: SQL | undefined;
    dialer: boolean;
    includeDetails: boolean;
    includeSoftware: boolean;
    saved: (typeof remoteServiceGrants.$inferSelect)[] | undefined;
    share: typeof remoteShares.$inferSelect | undefined;
  },
): RemoteDirectoryDevice {
  const presence = connectionPresence(owner, row, agentGuard);
  const connection = {
    id: row.id,
    displayName: row.displayName,
    kind: row.hostKind,
    lastSeenAt: lastSeenAt.toISOString(),
    ...(presence !== undefined ? { presence } : {}),
  };
  if (row.hostKind === "android") {
    return androidDirectoryDevice(row, saved, connection);
  }
  const supported = supportsTunnelV3(row.capabilities);
  const supportsRemoteDesktop =
    supported && row.capabilities.includes(NODE_SCREEN_CAPABILITY);
  const managed =
    row.hostKind === "standalone" &&
    row.capabilities.includes(REMOTE_SHARE_CAPABILITY);
  const features = browserFeatures(row.capabilities);
  const batch = row.hostKind === "desktop";
  const services = supported
    ? servicePolicies(supportsRemoteDesktop, saved ?? [], row, nowDate(), {
        resources: features.supportsResources,
      })
    : [];
  return {
    id: row.id,
    displayName: row.displayName,
    ...sessionFeatures(row.capabilities, row.hostKind),
    ...(!agentGuard ? features : {}),
    ...(includeDetails && includeSoftware
      ? softwareFields(
          row.appVersion,
          row.hostKind,
          row.capabilities.includes(REMOTE_UPDATE_CAPABILITY),
        )
      : {}),
    ...(managed ? { managed: true as const } : {}),
    ...(includeDetails && (managed || share)
      ? { sharing: audience(share ?? null) }
      : {}),
    ...directoryAccess(services, batch),
    connections: [
      {
        ...connection,
        supportsRemoteDesktop,
        ...terminalFeatures(row.capabilities, agentGuard, dialer),
        ...(dialer
          ? {
              supportsBrowser:
                row.hostKind === "desktop" &&
                supportsRemoteDesktop &&
                row.permissions.accessibility &&
                row.permissions.screenRecording &&
                row.capabilities.includes(NODE_CHROME_CAPABILITY),
            }
          : {}),
      },
    ],
  };
}

function directoryFields(includeStatus: boolean, liveOnly: boolean) {
  return {
    ...connectionFields(),
    // The live wire projection omits both names. Do not read them from hosts.
    ...(liveOnly ? { displayName: sql`''`.mapWith(pgTextDecoder) } : {}),
    hostKind: computerUseHosts.hostKind,
    hostStatus: computerUseHosts.status,
    sessionId: computerUseHosts.sessionId,
    endpointId: registeredEndpointSql,
    permissions: computerUseHosts.permissions,
    lastSeenAt: computerUseHosts.lastSeenAt,
    appVersion: computerUseHosts.appVersion,
    capabilities: computerUseHosts.supportedCapabilities,
    ...(includeStatus ? { host: hostAvailabilityFields } : {}),
  };
}

export const readSharedDeviceDirectory$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner,
    signal: AbortSignal,
  ): Promise<RemoteDirectoryDevice[]> => {
    const entries = await set(sharedDevices$, owner, undefined, signal, false);
    signal.throwIfAborted();
    return entries
      .map((entry) => {
        return entry.device;
      })
      .sort((a, b) => {
        return (
          a.displayName.localeCompare(b.displayName) || a.id.localeCompare(b.id)
        );
      });
  },
);

export const readRemoteDeviceDirectoryEntries$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    agent:
      | {
          active: SQL;
          inspect?: string;
          includeSoftware: boolean;
          dialer?: boolean;
        }
      | undefined,
    signal: AbortSignal,
    options?: {
      readonly liveOnly?: boolean;
      readonly includeShared?: boolean;
    },
  ): Promise<RemoteDirectoryDeviceEntry[]> => {
    const liveOnly = options?.liveOnly === true;
    const includeShared = options?.includeShared !== false;
    const { active: agentGuard, inspect } = agent ?? {};
    const db = get(db$);
    const devices: RemoteDirectoryDeviceEntry[] = [];
    signal.throwIfAborted();
    const ownedShares = await db
      .select({ share: remoteShares })
      .from(remoteShares)
      .innerJoin(
        computerUseHosts,
        eq(computerUseHosts.id, remoteShares.deviceId),
      )
      .where(and(ownedConnection(owner), agentGuard));
    signal.throwIfAborted();
    const audiences = new Map(
      ownedShares.map(({ share }) => {
        return [share.deviceId, share];
      }),
    );
    const grants = await db
      .select({ grant: remoteServiceGrants })
      .from(remoteServiceGrants)
      .innerJoin(
        computerUseHosts,
        eq(computerUseHosts.id, remoteServiceGrants.deviceId),
      )
      .where(and(ownedConnection(owner), agentGuard));
    signal.throwIfAborted();
    const byHost = new Map<
      string,
      (typeof remoteServiceGrants.$inferSelect)[]
    >();
    for (const { grant } of grants) {
      const entries = byHost.get(grant.deviceId) ?? [];
      entries.push(grant);
      byHost.set(grant.deviceId, entries);
    }
    const includeStatus = inspect !== undefined;
    const rows = await db
      .select({
        ...directoryFields(includeStatus, liveOnly),
        ...accessFields(owner, agentGuard),
      })
      .from(computerUseHosts)
      .where(and(ownedConnection(owner), agentGuard));
    signal.throwIfAborted();
    for (const { lastSeenAt, lastAccessedAt, host, ...row } of rows) {
      const requested = inspect === "all" || inspect === row.id;
      const device = directoryDevice(owner, row, lastSeenAt, {
        agentGuard,
        dialer: agent?.dialer === true,
        includeDetails: !agent || requested,
        includeSoftware: agent ? agent.includeSoftware : true,
        saved: byHost.get(row.id),
        share: audiences.get(row.id),
      });
      if (lastAccessedAt) {
        device.lastAccessedAt = lastAccessedAt.toISOString();
      }
      const viewers = browserViewerCapabilities(row.capabilities, row.hostKind);
      // Each availability check revalidates host authority through the database.
      if (requested && host) {
        devices.push({
          device: { ...device, ...(await set(inspection$, host, signal)) },
          viewers,
        });
      } else {
        devices.push({ device, viewers });
      }
    }
    if (includeShared) {
      devices.push(
        ...(await set(
          sharedDevices$,
          owner,
          agentGuard,
          signal,
          agent?.dialer === true,
        )),
      );
      signal.throwIfAborted();
    }
    return devices.sort((a, b) => {
      return (
        a.device.displayName.localeCompare(b.device.displayName) ||
        a.device.id.localeCompare(b.device.id)
      );
    });
  },
);

// Keep the installed clients' directory envelope until their compatibility floors advance.
export const readRemoteDeviceDirectory$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner,
    agent:
      | {
          active: SQL;
          inspect?: string;
          includeSoftware: boolean;
          dialer?: boolean;
        }
      | undefined,
    signal: AbortSignal,
    options?: {
      readonly liveOnly?: boolean;
      readonly includeShared?: boolean;
    },
  ): Promise<RemoteDirectoryDevice[]> => {
    const entries = await set(
      readRemoteDeviceDirectoryEntries$,
      owner,
      agent,
      signal,
      options,
    );
    signal.throwIfAborted();
    return entries.map((entry) => {
      return entry.device;
    });
  },
);
