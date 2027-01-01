import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import type { ComputerUpdateTarget } from "@okouai/api-contracts/contracts/remote-devices";
import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state } from "ccstate";
import { i18n } from "../i18n/index.ts";
import { computers$ } from "./computer-signals.ts";
import { deviceSidebarPresence } from "./okou-page/workspace-directory.ts";
import { ownedLiveDevices$ } from "./remote-device-directory.ts";
import { throwIfAbort } from "./utils.ts";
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

export interface ComputerUpdate extends ComputerUpdateTarget {
  readonly name: string;
  readonly latest: string;
  readonly product: "desktop" | "node";
  readonly supportsRemoteUpdate: boolean;
  readonly online: boolean | null;
}

export const computerUpdates$ = computed(async (get) => {
  const onlineMap = get(deviceSidebarPresence.onlineMap$);
  const [catalog, releases] = await Promise.all([
    get(ownedLiveDevices$),
    get(computerReleases$),
  ]);
  const updates = catalog.flatMap((device) => {
    const software = device.software;
    if (device.sharedWithMe || !software) {
      return [];
    }
    const latest = releases[software.product];
    if (!latest || !hasComputerUpdate(software.version, latest)) {
      return [];
    }
    return [
      {
        deviceId: device.id,
        name: device.displayName,
        currentVersion: software.version,
        latest,
        product: software.product,
        supportsRemoteUpdate: software.supportsRemoteUpdate,
        presence: device.connections[0]?.presence,
      },
    ];
  });
  const needsLegacy = updates.some((item) => {
    return item.presence === undefined;
  });
  const computers = needsLegacy ? await get(computers$) : undefined;
  const legacyPresence = needsLegacy
    ? await Promise.allSettled(
        updates.map(({ deviceId, presence }) => {
          if (presence !== undefined) {
            return null;
          }
          const computer = computers?.get(deviceId);
          return computer ? get(computer.online$) : false;
        }),
      )
    : undefined;
  const byDevice = new Map<string, ComputerUpdate>();
  for (const [index, { presence, ...update }] of updates.entries()) {
    let online: boolean | null;
    if (presence === null) {
      online = false;
    } else if (presence !== undefined) {
      online = onlineMap.get(update.deviceId) ?? null;
    } else {
      const status = legacyPresence?.[index];
      if (status?.status === "rejected") {
        throwIfAbort(status.reason);
      }
      online = status?.status === "fulfilled" ? status.value : null;
    }
    byDevice.set(update.deviceId, {
      ...update,
      online,
    });
  }
  return byDevice;
});

const selection$ = state<ReadonlySet<string>>(new Set());
export const selectedUpdates$ = computed((get) => {
  return get(selection$);
});
export const selectUpdates$ = command(({ set }, ids: readonly string[]) => {
  set(selection$, new Set(ids));
});

export const updateComputers$ = command(
  async (
    { get, set },
    targets: readonly ComputerUpdate[],
    signal: AbortSignal,
  ) => {
    const devices = targets.map(({ deviceId, currentVersion }) => {
      return { deviceId, currentVersion };
    });
    const { body } = await accept(
      get(apiClient$)(remoteDevicesContract).updateMany({
        body: { devices },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    const sent = new Set(body.sent);
    const unconfirmed = targets.filter(({ deviceId }) => {
      return !sent.has(deviceId);
    });
    const message = i18n.t(
      ($) => {
        return $.remoteDevices.updateSent;
      },
      { count: sent.size },
    );
    if (!unconfirmed.length) {
      toast.success(message);
      return;
    }
    const names = unconfirmed.map(({ name }) => {
      return name;
    });
    const warning = i18n.t(
      ($) => {
        return $.remoteDevices.updatesUnconfirmed;
      },
      { names: names.join(", ") },
    );
    if (sent.size) {
      toast.warning(message, { description: warning });
    } else {
      toast.error(warning);
    }
    set(invalidateRemoteDeviceDirectory$);
  },
);
