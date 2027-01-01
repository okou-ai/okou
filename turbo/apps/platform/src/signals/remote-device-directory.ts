import {
  savedComputers$,
  syncComputers$,
  syncedComputers$,
} from "./owned-computers.ts";
import { command, computed, state } from "ccstate";
import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { readDirectoryItem } from "@okouai/api-contracts/validators/remote-device-approval";
import { authenticatedSessionKey$ } from "./auth.ts";
import { naturalCollator$ } from "./locale-formatters.ts";
import { apiClient$ } from "./api-client.ts";
import { accept } from "../lib/accept.ts";

const revision$ = state(0);

export const directoryRevision$ = computed((get) => {
  return get(revision$);
});
export const invalidateRemoteDeviceDirectory$ = command(({ set }) => {
  set(revision$, (current) => {
    return current + 1;
  });
  set(syncComputers$);
});

export function compareComputerNames(
  collator: Intl.Collator,
  a: { readonly id: string; readonly displayName: string },
  b: { readonly id: string; readonly displayName: string },
) {
  return (
    collator.compare(a.displayName, b.displayName) || a.id.localeCompare(b.id)
  );
}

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

/**
 * Owned computers directly from local event sourcing, ordered purely by static
 * fields so the first frame matches the final order with zero layout jumps.
 */
export const ownedComputerRows$ = computed((get) => {
  const names = get(naturalCollator$);
  return [...get(savedComputers$)].sort((a, b) => {
    return compareComputerNames(names, a, b);
  });
});

/** Live owned computer details (grants, connections, software, presence target). */
export const ownedLiveDevices$ = computed((get) => {
  const read = get(syncedComputers$);
  return read?.key === get(authenticatedSessionKey$)
    ? read.result
    : Promise.resolve([]);
});

export const ownedLiveById$ = computed(async (get) => {
  const session = get(authenticatedSessionKey$);
  if (!session) {
    return new Map<string, RemoteDirectoryDevice>();
  }
  const read = get(syncedComputers$);
  if (read?.key !== session) {
    return undefined;
  }
  const devices = await read.result;
  return new Map(
    devices.map((device) => {
      return [device.id, device];
    }),
  );
});

/**
 * Devices shared with the current member. Loaded independently from personal
 * event sourcing so shared fetches never block or redraw owned devices.
 */
export const sharedDevices$ = computed(async (get) => {
  const session = get(authenticatedSessionKey$);
  get(directoryRevision$);
  const names = get(naturalCollator$);
  if (!session) {
    return [];
  }
  const client = get(apiClient$)(remoteDevicesContract);
  const response = await accept(client.shared(), [200, 404], undefined, {
    showErrorToast: false,
  });
  let devices: RemoteDirectoryDevice[];
  if (response.status === 200) {
    devices = response.body.devices.map(readDirectoryItem);
  } else {
    // Rollout fallback (surface: new web/app -> old API): older API builds do
    // not serve GET /api/remote-devices/shared yet. Remove once older API
    // builds are excluded from rollback.
    const fallback = await accept(client.list(), [200]);
    devices = fallback.body.devices
      .filter((device) => {
        return device.sharedWithMe;
      })
      .map(readDirectoryItem);
  }
  return devices.sort((a, b) => {
    return compareComputerNames(names, a, b);
  });
});

export const remoteDeviceDirectory$ = computed(async (get) => {
  const [owned, shared] = await Promise.all([
    get(ownedLiveDevices$),
    get(sharedDevices$),
  ]);
  return [...owned, ...shared].sort((a, b) => {
    return (
      a.displayName.localeCompare(b.displayName) || a.id.localeCompare(b.id)
    );
  });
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

export const ownedComputerCatalog$ = computed(async (get) => {
  const names = get(naturalCollator$);
  const devices = await get(ownedLiveDevices$);
  return [...devices].sort((a, b) => {
    return compareComputerNames(names, a, b);
  });
});

export const computerCatalog$ = computed(async (get) => {
  const names = get(naturalCollator$);
  const devices = await get(remoteDeviceDirectory$);
  return [...devices].sort((a, b) => {
    return compareComputerNames(names, a, b);
  });
});
