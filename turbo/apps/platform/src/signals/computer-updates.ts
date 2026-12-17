import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed } from "ccstate";
import { delay } from "signal-timers";
import { accept } from "../lib/accept.ts";
import { pageVersion$ } from "./page-signal.ts";
import { apiClient$ } from "./api-client.ts";
import {
  invalidateRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "./remote-devices.ts";

export const computerReleases$ = computed(async (get) => {
  get(pageVersion$);
  const result = await accept(
    get(apiClient$)(remoteDevicesContract).releases(),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return result.body;
});

export const updateComputer$ = command(
  async (
    { get, set },
    deviceId: string,
    currentVersion: string,
    latest: string,
    signal: AbortSignal,
  ) => {
    const response = await accept(
      get(apiClient$)(remoteDevicesContract).update({
        params: { deviceId },
        body: { currentVersion },
        fetchOptions: { signal },
      }),
      [202, 404, 409, 503],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (response.status !== 202) {
      set(invalidateRemoteDeviceDirectory$);
      return false;
    }
    // The updated app re-registers with its new version. That registration's
    // Ably notification reloads the directory, so the row shows the new
    // version as soon as the computer reconnects. Reload once at the deadline
    // in case the notification was missed.
    await delay(180_000, { signal });
    set(invalidateRemoteDeviceDirectory$);
    const devices = await get(remoteDeviceDirectory$);
    signal.throwIfAborted();
    const version = devices.find((item) => {
      return item.id === deviceId;
    })?.software?.version;
    return (
      version !== undefined &&
      (version === latest || hasComputerUpdate(latest, version))
    );
  },
);
