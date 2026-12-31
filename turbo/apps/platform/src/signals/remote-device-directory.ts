import { syncComputers$, syncedComputers$ } from "./owned-computers.ts";
import { command, computed, state } from "ccstate";
import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { authenticatedSessionKey$ } from "./auth.ts";
import { naturalCollator$ } from "./locale-formatters.ts";
import { apiClient$ } from "./api-client.ts";
import { accept } from "../lib/accept.ts";

const revision$ = state(0);
const recentAccess$ = state<{ session: string; ids: string[] } | null>(null);

// Local grants outrank this snapshot without comparing client and server clocks.
export const recordComputerAccess$ = command(
  ({ get, set }, session: string | null, deviceId: string) => {
    if (!session || get(authenticatedSessionKey$) !== session) {
      return;
    }
    const recent = get(recentAccess$);
    const previous = recent?.session === session ? recent.ids : [];
    const ids = previous.filter((id) => {
      return id !== deviceId;
    });
    ids.push(deviceId);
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
  set(syncComputers$);
});

export const hasPersonalComputer$ = computed(async (get) => {
  const session = get(authenticatedSessionKey$);
  get(directoryRevision$);
  if (!session) {
    return false;
  }
  const { body } = await accept(
    get(apiClient$)(remoteDevicesContract).hasPersonalComputer(),
    [200],
  );
  return body.hasComputer;
});

export const remoteDeviceDirectory$ = computed((get) => {
  const read = get(syncedComputers$);
  return read?.key === get(authenticatedSessionKey$)
    ? read.result
    : Promise.resolve([]);
});

export function terminalDevice(
  devices: readonly RemoteDirectoryDevice[] | undefined,
  deviceId: string,
) {
  const device = devices?.find((item) => {
    return item.id === deviceId;
  });
  const connection = device?.connections.find((c) => {
    return c.id === deviceId;
  });
  const terminal = !!connection?.supportsTerminal;
  const agent = terminal && !!connection?.supportsAgent;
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
