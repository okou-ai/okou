import { command, computed, state, type Command } from "ccstate";
import type { DesktopComputer, MacPanel } from "../lib/desktop-chat.ts";
import { detach, Reason } from "./utils.ts";
import { navigateToChat$ } from "./okou-page/nav.ts";
import { invalidateRemoteDeviceDirectory$ } from "./remote-device-directory.ts";

// undefined is Web (or an older Mac app), null is a verified helper awaiting
// its first snapshot. Never fall through to a Web stream during startup.
const native$ = state<DesktopComputer | null | undefined>(undefined);
export const thisMac$ = computed((get) => {
  return get(native$);
});

export const availableMacUpdate$ = computed((get) => {
  const mac = get(native$);
  return mac?.canCheckForUpdates ? mac.availableUpdateVersion : undefined;
});

export const setupDesktopComputer$ = command(
  (
    { get, set },
    syncViewers$: Command<void, []>,
    openSettings$: Command<Promise<void>, [AbortSignal]>,
    signal: AbortSignal,
  ) => {
    const bridge = window.okouDesktop?.computer;
    if (!bridge) {
      return;
    }
    set(native$, null);
    const unsubscribe = bridge.subscribe(
      (computer) => {
        if (signal.aborted) {
          return;
        }
        const previous = get(native$);
        set(native$, computer);
        set(syncViewers$);
        if (previous && previous.connectionId !== computer.connectionId) {
          set(invalidateRemoteDeviceDirectory$);
        }
      },
      (threadId) => {
        if (!signal.aborted) {
          set(navigateToChat$, threadId);
        }
      },
      () => {
        if (!signal.aborted) {
          detach(set(openSettings$, signal), Reason.DomCallback);
        }
      },
    );
    signal.addEventListener("abort", unsubscribe, { once: true });
  },
);

export function canOpenViewer(
  mac: DesktopComputer | null | undefined,
  action: "desktop" | "terminal",
  connectionId: string,
) {
  if (mac === undefined) {
    return true;
  }
  if (!mac?.computersAvailable) {
    return false;
  }
  return (
    mac.connectionId !== connectionId ||
    (action === "terminal" && mac.supportsLocalTerminal === true)
  );
}

export const openMacPanel$ = command(({ get }, action: MacPanel) => {
  const mac = get(native$);
  if (mac && (action !== "chrome" || mac.chromeAvailable)) {
    window.okouDesktop?.computer?.open(action);
  }
});

export const manageChromeProfile$ = command(
  ({ get }, action: "renameProfile" | "stopProfile", profileId: string) => {
    const mac = get(native$);
    if (mac?.chromeAvailable && mac.status === "online") {
      window.okouDesktop?.computer?.open(action, profileId);
    }
  },
);

export const openMacViewer$ = command(
  (
    { get },
    action: "desktop" | "terminal",
    connectionId: string,
    sessionId?: string,
  ) => {
    const mac = get(native$);
    const computer = window.okouDesktop?.computer;
    if (!computer || !mac || !canOpenViewer(mac, action, connectionId)) {
      return false;
    }
    if (action === "terminal" && sessionId) {
      if (!mac.supportsTerminalSession) {
        return false;
      }
      computer.open(action, connectionId, sessionId);
    } else {
      computer.open(action, connectionId);
    }
    return true;
  },
);
