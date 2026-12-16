import type {
  RemoteDeviceConnectionKind,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { computed, type Computed } from "ccstate";
import { remoteDeviceDirectory$ } from "./remote-device-directory.ts";
import { remoteHostStatus$ } from "./remote-devices.ts";

export type ComputerSharing = "shared" | "sharedWithMe";

/**
 * What every computer surface renders for one connection. Each value is read
 * from the shared directory and presence lists, so a list of computers still
 * costs one request per list rather than one per row.
 */
export interface ComputerSignals {
  readonly connectionId: string;
  readonly name$: Computed<Promise<string | null>>;
  readonly kind$: Computed<Promise<RemoteDeviceConnectionKind | null>>;
  readonly sharing$: Computed<Promise<ComputerSharing | null>>;
  /** `null` while no mounted reader has loaded presence for this host. */
  readonly online$: Computed<Promise<boolean | null>>;
  readonly latencyMs$: Computed<Promise<number | null>>;
}

export function computerSharing(
  device: Pick<RemoteDeviceDirectoryItem, "sharedWithMe" | "sharing">,
): ComputerSharing | null {
  if (device.sharedWithMe) {
    return "sharedWithMe";
  }
  return device.sharing && device.sharing.scope !== "private" ? "shared" : null;
}

const connections$ = computed(async (get) => {
  const entries = new Map<
    string,
    {
      readonly device: RemoteDeviceDirectoryItem;
      readonly kind: RemoteDeviceConnectionKind;
    }
  >();
  for (const device of await get(remoteDeviceDirectory$)) {
    for (const connection of device.connections) {
      entries.set(connection.id, { device, kind: connection.kind });
    }
  }
  return entries;
});

function createComputerSignals(connectionId: string): ComputerSignals {
  const entry$ = computed(async (get) => {
    return (await get(connections$)).get(connectionId);
  });
  const host$ = computed(async (get) => {
    return (await get(remoteHostStatus$))?.get(connectionId);
  });
  return {
    connectionId,
    name$: computed(async (get) => {
      return (await get(entry$))?.device.displayName ?? null;
    }),
    kind$: computed(async (get) => {
      return (await get(entry$))?.kind ?? null;
    }),
    sharing$: computed(async (get) => {
      const entry = await get(entry$);
      return entry ? computerSharing(entry.device) : null;
    }),
    online$: computed(async (get) => {
      const host = await get(host$);
      return host ? host.status === "online" : null;
    }),
    latencyMs$: computed(async (get) => {
      const host = await get(host$);
      return host?.status === "online" ? (host.ablyLatencyMs ?? null) : null;
    }),
  };
}

// Rows keep their signals across directory refreshes, and a computer that
// leaves the directory releases its signals with it.
function createComputerSignalsRegistry() {
  let byConnectionId = new Map<string, ComputerSignals>();
  return {
    reconcile(
      connectionIds: Iterable<string>,
    ): ReadonlyMap<string, ComputerSignals> {
      const next = new Map<string, ComputerSignals>();
      for (const connectionId of connectionIds) {
        next.set(
          connectionId,
          byConnectionId.get(connectionId) ??
            createComputerSignals(connectionId),
        );
      }
      byConnectionId = next;
      return next;
    },
  };
}

const computerSignalsRegistry$ = computed(() => {
  return createComputerSignalsRegistry();
});

/** Every visible connection's computer signals, keyed by connection id. */
export const computers$ = computed(async (get) => {
  const connections = await get(connections$);
  return get(computerSignalsRegistry$).reconcile(connections.keys());
});
