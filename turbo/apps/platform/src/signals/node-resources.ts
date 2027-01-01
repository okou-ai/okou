import { command, computed, state } from "ccstate";
import { createSingleDevicePresence } from "./computer-presence.ts";
import {
  setDeviceStreamLoop$,
  type DeviceStreamLoop,
  type ResourceFrame,
  type ResourceSample,
} from "./device-stream.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "./remote-device-directory.ts";
import { onDomEventFn, resetSignal } from "./utils.ts";

export type { ResourceSample };
type ResourceReading = ResourceSample | null | undefined;

export function createResourceMonitor() {
  const sample$ = state<ResourceReading>(undefined);
  const deviceId$ = state<string | undefined>(undefined);
  const loop$ = state<DeviceStreamLoop | undefined>(undefined);
  const resetStream$ = resetSignal();

  const receive$ = command(({ set }, frame: ResourceFrame) => {
    if (frame.type === "sample") {
      set(sample$, frame.sample);
    } else {
      set(sample$, (last) => {
        return last ? { ...last, stale: true } : null;
      });
    }
  });

  const onPresence$ = command(
    ({ get, set }, changedId: string, online: boolean | null) => {
      if (get(deviceId$) !== changedId) {
        return;
      }
      const loop = get(loop$);
      if (!loop) {
        return;
      }
      if (online === false) {
        set(loop.suspend$);
        set(sample$, (last) => {
          return last ? { ...last, stale: true } : null;
        });
      } else if (online === true && !document.hidden) {
        set(loop.ensure$);
      }
    },
  );

  const presence = createSingleDevicePresence(onPresence$);

  const watch$ = command(
    ({ set }, id: string | undefined, owner: AbortSignal) => {
      const signal = set(resetStream$, owner);
      set(deviceId$, id);
      set(loop$, undefined);
      set(presence.watch$, id, signal);
      if (!id) {
        set(sample$, undefined);
        return;
      }
      if (document.hidden) {
        return;
      }
      const subscription = set(
        setDeviceStreamLoop$,
        { deviceId: id, topic: "resources", loopCommand$: receive$ },
        signal,
      );
      set(loop$, subscription);
    },
  );

  return {
    watch$,
    start$: command(async ({ get, set }, id: string, signal: AbortSignal) => {
      const devices = await get(remoteDeviceDirectory$);
      signal.throwIfAborted();
      if (terminalDevice(devices, id).device?.supportsResources) {
        const follow = () => {
          set(watch$, id, signal);
        };
        signal.addEventListener(
          "abort",
          () => {
            set(presence.clear$);
            set(deviceId$, undefined);
            set(loop$, undefined);
            set(sample$, undefined);
          },
          { once: true },
        );
        document.addEventListener("visibilitychange", onDomEventFn(follow), {
          signal,
        });
        follow();
      }
    }),
    sample$: computed((get) => {
      return get(sample$);
    }),
  };
}

export function usedPercent(available: number, total: number) {
  return Math.round(100 * (Math.max(0, total - available) / total));
}
