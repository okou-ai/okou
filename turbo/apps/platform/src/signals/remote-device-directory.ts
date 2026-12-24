import { command, computed, state } from "ccstate";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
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

export const remoteDeviceInventory$ = computed(async (get) => {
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

// Phone entries count toward the owner's allowance but cannot be used by
// the computer dashboard, project folders, chat mentions or grant pickers.
export function isComputerDevice(device: RemoteDirectoryDevice) {
  return device.connections.every((connection) => {
    return connection.kind === "desktop" || connection.kind === "standalone";
  });
}

export const remoteDeviceDirectory$ = computed(async (get) => {
  const devices = await get(remoteDeviceInventory$);
  return devices.filter(isComputerDevice);
});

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
  const devices = await get(remoteDeviceInventory$);
  return [...devices].sort((a, b) => {
    return (
      rank(b) - rank(a) ||
      (b.lastAccessedAt ?? "").localeCompare(a.lastAccessedAt ?? "") ||
      names.compare(a.displayName, b.displayName) ||
      a.id.localeCompare(b.id)
    );
  });
});

export const computerPanelDevices$ = computed(async (get) => {
  const devices = await get(computerCatalog$);
  return devices.filter(isComputerDevice);
});
