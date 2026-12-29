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
import { and, desc, eq, isNull, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { HTTPException } from "hono/http-exception";
import { nullableDriverValueDecoder } from "../../lib/db-structured-result";
import { settle } from "../utils";
import {
  computerUseHostAvailability$,
  hostAvailabilityFields,
} from "./computer-use.service";
import type { ComputerUseHostKind } from "@okouai/api-contracts/contracts/computer-use";
import {
  NODE_SCREEN_CAPABILITY,
  NODE_RESOURCES_CAPABILITY,
  NODE_AGENT_CATALOG,
  NODE_AGENT_CAPABILITY,
  NODE_TERMINAL_CAPABILITY,
  NODE_AGENT_PTY_CAPABILITY,
  NODE_CHROME_CAPABILITY,
  supportsTunnelV3,
  supportsV3ServiceSessions,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { db$ } from "../external/db";

import type { RemoteDeviceOwner } from "./remote-device-access";

export function connectionFields() {
  return {
    id: computerUseHosts.id,
    displayName: computerUseHosts.displayName,
    accessAllowed: computerUseHosts.accessAllowed,
    accessExpiresAt: computerUseHosts.accessExpiresAt,
  };
}

export function ownedConnection(owner: RemoteDeviceOwner, id?: string) {
  return and(
    eq(computerUseHosts.orgId, owner.orgId),
    eq(computerUseHosts.userId, owner.userId),
    id ? eq(computerUseHosts.id, id) : undefined,
    isNull(computerUseHosts.revokedAt),
  );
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
    const devices: RemoteDirectoryDevice[] = [];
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
          eq(remoteMemberGrants.connectionId, computerUseHosts.id),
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

function catalogFeatures(
  capabilities: readonly string[],
  agentGuard: SQL | undefined,
  share: unknown,
) {
  return !share && !agentGuard && capabilities.includes(NODE_AGENT_CATALOG)
    ? { supportsAgentCatalog: true }
    : {};
}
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
        ...(capabilities.includes(NODE_AGENT_CAPABILITY)
          ? { supportsAgent: true }
          : {}),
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

function directoryDevice(
  row: Pick<
    typeof computerUseHosts.$inferSelect,
    "id" | "displayName" | "accessAllowed" | "accessExpiresAt" | "hostKind"
  > & {
    appVersion: string;
    permissions: typeof computerUseHosts.$inferSelect.permissions;
    capabilities: readonly string[];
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
  const connection = {
    id: row.id,
    displayName: row.displayName,
    kind: row.hostKind,
    lastSeenAt: lastSeenAt.toISOString(),
  };
  if (row.hostKind === "android") {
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
        ...catalogFeatures(row.capabilities, agentGuard, share),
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

function directoryFields(includeStatus: boolean) {
  return {
    ...connectionFields(),
    hostKind: computerUseHosts.hostKind,
    permissions: computerUseHosts.permissions,
    lastSeenAt: computerUseHosts.lastSeenAt,
    appVersion: computerUseHosts.appVersion,
    capabilities: computerUseHosts.supportedCapabilities,
    ...(includeStatus ? { host: hostAvailabilityFields } : {}),
  };
}

// Keep the installed clients' directory envelope until their compatibility floors advance.
export const readRemoteDeviceDirectory$ = command(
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
  ): Promise<RemoteDirectoryDevice[]> => {
    const { active: agentGuard, inspect } = agent ?? {};
    const db = get(db$);
    const devices: RemoteDirectoryDevice[] = [];
    signal.throwIfAborted();
    const ownedShares = await db
      .select({ share: remoteShares })
      .from(remoteShares)
      .innerJoin(
        computerUseHosts,
        eq(computerUseHosts.id, remoteShares.connectionId),
      )
      .where(and(ownedConnection(owner), agentGuard));
    signal.throwIfAborted();
    const audiences = new Map(
      ownedShares.map(({ share }) => {
        return [share.connectionId, share];
      }),
    );
    const grants = await db
      .select({ grant: remoteServiceGrants })
      .from(remoteServiceGrants)
      .innerJoin(
        computerUseHosts,
        eq(computerUseHosts.id, remoteServiceGrants.connectionId),
      )
      .where(and(ownedConnection(owner), agentGuard));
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
    const rows = await db
      .select({
        ...directoryFields(includeStatus),
        ...accessFields(owner, agentGuard),
      })
      .from(computerUseHosts)
      .where(and(ownedConnection(owner), agentGuard));
    signal.throwIfAborted();
    for (const { lastSeenAt, lastAccessedAt, host, ...row } of rows) {
      const requested = inspect === "all" || inspect === row.id;
      const device = directoryDevice(row, lastSeenAt, {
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
      // Each availability check revalidates host authority through the database.
      if (requested && host) {
        devices.push({ ...device, ...(await set(inspection$, host, signal)) });
      } else {
        devices.push(device);
      }
    }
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
    return devices.sort((a, b) => {
      return (
        a.displayName.localeCompare(b.displayName) || a.id.localeCompare(b.id)
      );
    });
  },
);
