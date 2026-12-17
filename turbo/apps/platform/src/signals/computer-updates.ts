import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { pageVersion$ } from "./page-signal.ts";
import { apiClient$ } from "./api-client.ts";
import { invalidateRemoteDeviceDirectory$ } from "./remote-devices.ts";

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
    return true;
  },
);
