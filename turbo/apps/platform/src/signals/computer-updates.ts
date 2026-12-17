import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { pageVersion$ } from "./page-signal.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { computers$ } from "./computer-signals.ts";
import { invalidateRemoteDeviceDirectory$ } from "./remote-devices.ts";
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
    // Registration and presence notifications invalidate this host's read.
    // Refresh once at the deadline in case a notification was missed.
    const deadline = now() + 180_000;
    let verified = false;
    await waitLoopUntil(
      async () => {
        const expired = now() >= deadline;
        if (expired) {
          set(invalidateRemoteDeviceDirectory$);
        }
        const computer = (await get(computers$)).get(deviceId);
        const host = computer ? await get(computer.host$) : null;
        signal.throwIfAborted();
        verified =
          host?.status === "online" &&
          (host.appVersion === latest ||
            hasComputerUpdate(latest, host.appVersion));
        return verified || expired;
      },
      2000,
      signal,
    );
    return verified;
  },
);
