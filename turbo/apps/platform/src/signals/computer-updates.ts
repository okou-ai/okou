import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed, state } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { invalidateRemoteDeviceDirectory$ } from "./remote-devices.ts";

const releasesReload$ = state(0);
export const reloadComputerReleases$ = command(({ set }) => {
  set(releasesReload$, (value) => {
    return value + 1;
  });
});

export const computerReleases$ = computed(async (get) => {
  get(releasesReload$);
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
