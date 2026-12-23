import { command, computed, state } from "ccstate";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { readDirectoryItem } from "@okouai/api-contracts/validators/remote-device-approval";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { authenticatedSessionKey$ } from "./auth.ts";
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
