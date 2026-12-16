import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { command, computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { pageVersion$ } from "./page-signal.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import {
  invalidateRemoteDeviceDirectory$,
  remoteHostStatus$,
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

export function hasComputerUpdate(
  version: string,
  latest: string | null | undefined,
) {
  const stable = /^\d+\.\d+\.\d+$/u;
  if (!latest || !stable.test(version) || !stable.test(latest)) {
    return false;
  }
  const installed = version.split(".").map(Number);
  const available = latest.split(".").map(Number);
  for (const [index, part] of installed.entries()) {
    const next = available[index];
    if (next !== undefined && next !== part) {
      return next > part;
    }
  }
  return false;
}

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
    // Registration and presence notifications invalidate this shared read.
    // Refresh once at the deadline in case a notification was missed.
    const deadline = now() + 180_000;
    let verified = false;
    await waitLoopUntil(
      async () => {
        const expired = now() >= deadline;
        if (expired) {
          set(invalidateRemoteDeviceDirectory$);
        }
        const host = (await get(remoteHostStatus$))?.get(deviceId);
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
