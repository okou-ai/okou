import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { pageVersion$ } from "./page-signal.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import {
  invalidateRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "./remote-devices.ts";
import { waitLoopUntil } from "./utils.ts";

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
    // The updated app re-registers with its new version, which proves it
    // restarted; presence is not needed. Registration notifications refresh
    // the directory, and the deadline refreshes once in case one was missed.
    const deadline = now() + 180_000;
    let verified = false;
    await waitLoopUntil(
      async () => {
        const expired = now() >= deadline;
        if (expired) {
          set(invalidateRemoteDeviceDirectory$);
        }
        const device = (await get(remoteDeviceDirectory$)).find((item) => {
          return item.id === deviceId;
        });
        signal.throwIfAborted();
        const version = device?.software?.version;
        verified =
          version !== undefined &&
          (version === latest || hasComputerUpdate(latest, version));
        return verified || expired;
      },
      2000,
      signal,
    );
    return verified;
  },
);
