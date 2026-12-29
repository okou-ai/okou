import { onRef } from "./utils.ts";
import { onExpiry } from "./wait-until-expiry.ts";
import { now } from "../lib/time.ts";
import { command, computed, state } from "ccstate";
import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { readDirectoryItem } from "@okouai/api-contracts/validators/remote-device-approval";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { authenticatedSessionKey$ } from "./auth.ts";
import { naturalCollator$ } from "./locale-formatters.ts";
import { apiClient$ } from "./api-client.ts";
import { accept } from "../lib/accept.ts";

const revision$ = state(0);
const recentAccess$ = state<{ session: string; ids: string[] } | null>(null);

// Local grants outrank this snapshot without comparing client and server clocks.
export const recordComputerAccess$ = command(
  ({ get, set }, session: string | null, connectionId: string) => {
    if (!session || get(authenticatedSessionKey$) !== session) {
      return;
    }
    const recent = get(recentAccess$);
    const previous = recent?.session === session ? recent.ids : [];
    const ids = previous.filter((id) => {
      return id !== connectionId;
    });
    ids.push(connectionId);
    set(recentAccess$, { session, ids });
  },
);

export const directoryRevision$ = computed((get) => {
  return get(revision$);
});
export const invalidateRemoteDeviceDirectory$ = command(({ set }) => {
  set(recentAccess$, null);
  set(revision$, (current) => {
    return current + 1;
  });
});

export const remoteDeviceDirectory$ = computed(async (get) => {
  const session = get(authenticatedSessionKey$);
  get(directoryRevision$);
  if (!session) {
    return [];
  }
  const { body } = await accept(
    get(apiClient$)(remoteDevicesContract).list(),
    [200],
  );
  return body.devices.map(readDirectoryItem);
});

export function terminalDevice(
  devices: readonly RemoteDirectoryDevice[] | undefined,
  connectionId: string,
  agentsEnabled = false,
) {
  const device = devices?.find((item) => {
    return item.connections.some((c) => {
      return c.id === connectionId;
    });
  });
  const connection = device?.connections.find((c) => {
    return c.id === connectionId;
  });
  const terminal = !!connection?.supportsTerminal;
  const agent = terminal && !!connection?.supportsAgent && agentsEnabled;
  return { device, connection, terminal, agent };
}

export function canOpenBrowserPanel(
  device: Pick<RemoteDirectoryDevice, "ownerAccess" | "supportsResources">,
  connection:
    | Pick<RemoteDeviceConnection, "supportsTerminal" | "supportsRemoteDesktop">
    | undefined,
) {
  return Boolean(
    connection &&
    (device.ownerAccess ||
      device.supportsResources ||
      connection.supportsTerminal ||
      connection.supportsRemoteDesktop),
  );
}

// Keep the displayed order until the refreshed inventory actually arrives.
export const computerCatalog$ = computed(async (get) => {
  const recent = get(recentAccess$);
  const ranks = new Map<string, number>();
  if (recent && recent.session === get(authenticatedSessionKey$)) {
    for (const [index, id] of recent.ids.entries()) {
      ranks.set(id, index + 1);
    }
  }
  const names = get(naturalCollator$);
  function rank(device: RemoteDirectoryDevice) {
    return ranks.get(device.connections[0]?.id ?? device.id) ?? 0;
  }
  const devices = await get(remoteDeviceDirectory$);
  return [...devices].sort((a, b) => {
    return (
      rank(b) - rank(a) ||
      (b.lastAccessedAt ?? "").localeCompare(a.lastAccessedAt ?? "") ||
      names.compare(a.displayName, b.displayName) ||
      a.id.localeCompare(b.id)
    );
  });
});

// Time passing changes the interpretation of grants, not the inventory.
// Wake visible consumers only at a deadline, without issuing another list GET.
const expiredAt$ = state(0);
export const accessExpiry$ = computed((get) => {
  return get(expiredAt$);
});
export const nextAccessExpiry$ = computed(async (get) => {
  get(accessExpiry$);
  const devices = await get(remoteDeviceDirectory$);
  const time = now();
  let next = Infinity;
  for (const device of devices) {
    const deadlines = [
      device.accessExpiresAt,
      ...(device.services ?? []).map((service) => {
        return service.expiresAt;
      }),
    ];
    for (const deadline of deadlines) {
      const at = deadline ? Date.parse(deadline) : Number.NaN;
      if (at > time && at < next) {
        next = at;
      }
    }
  }
  return Number.isFinite(next) ? next : null;
});

export const accessExpiryRef$ = onRef(
  command(
    ({ set }, _element: HTMLElement, deadline: number, signal: AbortSignal) => {
      onExpiry(
        deadline,
        () => {
          set(expiredAt$, deadline);
        },
        signal,
      );
    },
  ),
);
