import type {
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computed, type Computed } from "ccstate";
import { computerPresenceWatchers$ } from "./computer-presence.ts";
import { remoteDeviceDirectory$ } from "./remote-device-directory.ts";
import { createRemoteHostDetail } from "./remote-devices.ts";

export type ComputerSharing = "shared" | "sharedWithMe";

/**
 * What every computer surface renders for one connection. Identity comes from
 * the shared directory list. Live online state comes from Ably Presence for
 * owned connections; shared connections do not expose owner presence.
 */
export interface ComputerSignals {
  readonly deviceId: string;
  readonly kind$: Computed<Promise<RemoteDeviceConnectionKind | null>>;
  readonly name$: Computed<Promise<string | null>>;
  readonly sharing$: Computed<Promise<ComputerSharing | null>>;
  /** `true` online, `false` offline, `null` when shared or unavailable. */
  readonly online$: Computed<Promise<boolean | null>>;
}

function computerSharing(
  device: Pick<RemoteDirectoryDevice, "sharedWithMe" | "sharing">,
): ComputerSharing | null {
  if (device.sharedWithMe) {
    return "sharedWithMe";
  }
  return device.sharing && device.sharing.scope !== "private" ? "shared" : null;
}

interface ConnectionEntry {
  readonly device: RemoteDirectoryDevice;
  readonly connection: RemoteDeviceConnection;
}

const connections$ = computed(async (get) => {
  const entries = new Map<string, ConnectionEntry>();
  for (const device of await get(remoteDeviceDirectory$)) {
    for (const connection of device.connections) {
      entries.set(connection.id, { device, connection });
    }
  }
  return entries;
});

function createComputerSignals(deviceId: string): ComputerSignals {
  const entry$ = computed(async (get) => {
    return (await get(connections$)).get(deviceId);
  });
  // Rollout fallback (surface: new web/app -> old API): older API responses
  // omit connection.presence (`undefined`). Remove once API versions omitting
  // connection.presence are no longer serving or retained for rollback.
  const legacyPresenceReadable$ = computed(async (get) => {
    const entry = await get(entry$);
    return (
      entry !== undefined &&
      !entry.device.sharedWithMe &&
      entry.connection.presence === undefined
    );
  });
  const legacyHost$ = createRemoteHostDetail(deviceId, legacyPresenceReadable$);
  return {
    deviceId,
    kind$: computed(async (get) => {
      return (await get(entry$))?.connection.kind ?? null;
    }),
    name$: computed(async (get) => {
      return (await get(entry$))?.device.displayName ?? null;
    }),
    sharing$: computed(async (get) => {
      const entry = await get(entry$);
      return entry ? computerSharing(entry.device) : null;
    }),
    online$: computed(async (get) => {
      const watcher = get(computerPresenceWatchers$).get(deviceId);
      const liveOnline = watcher ? get(watcher.online$) : undefined;
      const entry = await get(entry$);
      if (!entry || entry.device.sharedWithMe) {
        return null;
      }
      if (entry.connection.presence !== undefined) {
        if (entry.connection.presence === null) {
          return false;
        }
        return liveOnline ?? null;
      }
      const host = await get(legacyHost$);
      return host ? host.status === "online" : null;
    }),
  };
}

/** Stands in for a connection that is not in the directory. */
export const noComputerOnline$: Computed<Promise<boolean | null>> = computed(
  () => {
    return Promise.resolve(null);
  },
);

// Rows keep their signals across directory refreshes, and a computer that
// leaves the directory releases its signals with it.
function createComputerSignalsRegistry() {
  let byDeviceId = new Map<string, ComputerSignals>();
  return {
    reconcile(
      deviceIds: Iterable<string>,
    ): ReadonlyMap<string, ComputerSignals> {
      const next = new Map<string, ComputerSignals>();
      for (const deviceId of deviceIds) {
        next.set(
          deviceId,
          byDeviceId.get(deviceId) ?? createComputerSignals(deviceId),
        );
      }
      byDeviceId = next;
      return next;
    },
  };
}

const computerSignalsRegistry$ = computed(() => {
  return createComputerSignalsRegistry();
});

/** Computer signals keyed by connection id. */
export const computers$ = computed(async (get) => {
  const connections = await get(connections$);
  return get(computerSignalsRegistry$).reconcile(connections.keys());
});
