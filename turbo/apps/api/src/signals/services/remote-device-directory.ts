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
  type RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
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
  supportsTunnelV3,
  supportsV3ServiceSessions,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { db$ } from "../external/db";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { isTunnelV3Enabled } from "./iroh-transport";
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
          ...sessionFeatures(host.capabilities, tunnelV3Enabled),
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
                supportsTransport(host.capabilities, tunnelV3Enabled) &&
                host.capabilities.includes(NODE_SCREEN_CAPABILITY),
              ...terminalFeatures(
                host.capabilities,
                runActive,
                tunnelV3Enabled,
              ),
              sshDependencyIds: [],
            },
          ],
        });
      }
    }
    return devices;
  },
);

function supportsTransport(capabilities: readonly string[], v3: boolean) {
  return v3
    ? supportsTunnelV3(capabilities)
    : capabilities.includes(NODE_TUNNEL_CAPABILITY);
}

function sessionFeatures(capabilities: readonly string[], v3: boolean) {
  if (v3) {
    return {
      tunnelV3Enabled: true,
      supportsTunnelV3: supportsTunnelV3(capabilities),
      serviceSessions: supportsV3ServiceSessions(capabilities),
    };
  }
  return supportsServiceSessions(capabilities) ? { serviceSessions: true } : {};
}

function terminalFeatures(
  capabilities: readonly string[],
  runActive: SQL | undefined,
  tunnelV3Enabled: boolean,
) {
  return !runActive &&
    supportsTransport(capabilities, tunnelV3Enabled) &&
    capabilities.includes(NODE_TERMINAL_CAPABILITY)
    ? { supportsTerminal: true }
    : {};
}

function browserFeatures(
  capabilities: readonly string[],
  tunnelV3Enabled: boolean,
): Pick<
  RemoteDeviceDirectoryItem,
  "ownerAccess" | "desktopUpdateRequired" | "supportsResources"
> {
  if (!supportsTransport(capabilities, tunnelV3Enabled)) {
    return {};
  }
  const outdatedScreen =
    capabilities.includes("node.screen.v1") &&
    !capabilities.includes(NODE_SCREEN_CAPABILITY);
  return {
    ownerAccess: true,
    ...(outdatedScreen ? { desktopUpdateRequired: true } : {}),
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
  node: boolean | string | null,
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
    sessionId: string | null;
    appVersion: string;
    capabilities: readonly string[];
  },
  lastSeenAt: Date,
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
  const supported = supportsTransport(row.capabilities, tunnelV3Enabled);
  const supportsRemoteDesktop =
    supported && row.capabilities.includes(NODE_SCREEN_CAPABILITY);
  const node = row.sessionId && isNodeHostSessionId(row.sessionId);
  const managed = node && row.capabilities.includes(REMOTE_SHARE_CAPABILITY);
  const features = browserFeatures(row.capabilities, tunnelV3Enabled);
  const batch = node === false;
  const services = supported
    ? servicePolicies(supportsRemoteDesktop, saved ?? [], row, nowDate(), {
        resources: features.supportsResources,
      })
    : [];
  return {
    id: row.id,
    displayName: row.displayName,
    ...sessionFeatures(row.capabilities, tunnelV3Enabled),
    ...(!runActive ? features : {}),
    ...(includeDetails && includeSoftware
      ? softwareFields(
          row.appVersion,
          node,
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
        id: row.id,
        displayName: row.displayName,
        kind: "desktop",
        lastSeenAt: lastSeenAt.toISOString(),
        supportsRemoteDesktop,
        ...terminalFeatures(row.capabilities, runActive, tunnelV3Enabled),
        sshDependencyIds: [],
      },
    ],
  };
}

function directoryFields(includeStatus: boolean) {
  return {
    ...connectionFields(),
    lastSeenAt: computerUseHosts.lastSeenAt,
    sessionId: computerUseHosts.sessionId,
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
    const ownedShares = await db
      .select({ share: remoteShares })
      .from(remoteShares)
      .innerJoin(
        computerUseHosts,
        eq(computerUseHosts.id, remoteShares.connectionId),
      )
      .where(and(ownedConnection(owner), runActive));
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
      .where(and(ownedConnection(owner), runActive));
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
      .select(directoryFields(includeStatus))
      .from(computerUseHosts)
      .where(and(ownedConnection(owner), runActive));
    signal.throwIfAborted();
    for (const { lastSeenAt, host, ...row } of rows) {
      const requested = inspect === "all" || inspect === row.id;
      const device = directoryDevice(row, lastSeenAt, {
        runActive,
        includeDetails: !run || requested,
        includeSoftware: run ? run.includeSoftware : true,
        tunnelV3Enabled,
        saved: byHost.get(row.id),
        share: audiences.get(row.id),
      });
      // Each availability check revalidates host authority through the database.
      if (requested && host) {
        const result = await settle(
          set(computerUseHostAvailability$, host, nowDate(), signal, {
            v3: tunnelV3Enabled,
          }),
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
    devices.push(
      ...(await set(sharedDevices$, owner, runActive, tunnelV3Enabled, signal)),
    );
    signal.throwIfAborted();
    return devices.sort((a, b) => {
      return (
        a.displayName.localeCompare(b.displayName) || a.id.localeCompare(b.id)
      );
    });
  },
);
