import { command, computed, state, type Command } from "ccstate";
import type {
  DesktopComputer,
  MacPanel,
  MacSetting,
} from "../lib/desktop-chat.ts";
import { detach, onRef, Reason } from "./utils.ts";
import { navigateToChat$ } from "./okou-page/nav.ts";
import { invalidateRemoteDeviceDirectory$ } from "./remote-device-directory.ts";

// undefined is Web (or an older Mac app), null is a verified helper awaiting
// its first snapshot. Never fall through to a Web stream during startup.
const native$ = state<DesktopComputer | null | undefined>(undefined);
// An empty port list does not say whether the extension is installed.
// Remember a successful connection only for this verified chat session.
const sawChrome$ = state(false);
export const reconnectingChrome$ = computed((get) => {
  return get(sawChrome$) && get(native$)?.settings?.profiles.length === 0;
});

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
    agentHostOnline$: Command<void, [string]>,
    openSettings$: Command<Promise<void>, [AbortSignal]>,
    signal: AbortSignal,
  ) => {
    const bridge = window.okouDesktop?.computer;
    if (!bridge) {
      return;
    }
    set(native$, null);
    set(sawChrome$, false);
    const unsubscribe = bridge.subscribe(
      (computer) => {
        if (signal.aborted) {
          return;
        }
        const previous = get(native$);
        if (computer.settings?.profiles.length) {
          set(sawChrome$, true);
        }
        if (!computer.chromeAvailable || computer.status !== "online") {
          set(guideProfiles$, null);
        }
        const draft = get(chromeDraft$);
        if (
          draft &&
          (!computer.chromeAvailable ||
            computer.status !== "online" ||
            !computer.settings?.profiles.some((profile) => {
              return profile.profileId === draft.profileId;
            }))
        ) {
          set(chromeDraft$, null);
        }
        set(native$, computer);
        set(syncViewers$);
        if (
          computer.connectionId &&
          computer.status === "online" &&
          (previous?.status !== "online" ||
            previous.connectionId !== computer.connectionId)
        ) {
          set(agentHostOnline$, computer.connectionId);
        }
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

export const applyMacSetting$ = command(({ get }, request: MacSetting) => {
  const mac = get(native$);
  if (!mac?.supportsInWindowSettings || mac.busy) {
    return false;
  }
  return window.okouDesktop?.computer?.applySetting?.(request) ?? false;
});

const guideProfiles$ = state<readonly string[] | null>(null);
export const chromeGuideProfiles$ = computed((get) => {
  return get(guideProfiles$);
});
export const showChromeGuide$ = command(({ get, set }, open: boolean) => {
  const mac = get(native$);
  if (
    !open ||
    !mac?.chromeAvailable ||
    !mac.settings ||
    mac.status !== "online"
  ) {
    set(guideProfiles$, null);
  } else if (mac.supportsInWindowSettings) {
    set(
      guideProfiles$,
      mac.settings.profiles.map((profile) => {
        return profile.profileId;
      }),
    );
  } else {
    set(openMacPanel$, "installChrome");
  }
});

const chromeDraft$ = state<{
  readonly profileId: string;
  readonly name: string;
} | null>(null);
export const mountChromeSettings$ = onRef(
  command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(guideProfiles$, null);
        set(chromeDraft$, null);
      },
      { once: true },
    );
  }),
);
export const chromeNameDraft$ = computed((get) => {
  return get(chromeDraft$);
});
export const editChromeName$ = command(
  ({ set }, profileId: string, name: string) => {
    set(chromeDraft$, {
      profileId,
      name: Array.from(name.replace(/[\p{Cc}\p{Cs}]/gu, ""))
        .slice(0, 40)
        .join(""),
    });
  },
);
export const cancelChromeName$ = command(({ set }) => {
  set(chromeDraft$, null);
});
export const saveChromeName$ = command(({ get, set }, profileId: string) => {
  const mac = get(native$);
  const draft = get(chromeDraft$);
  if (
    draft?.profileId !== profileId ||
    !mac?.chromeAvailable ||
    mac.status !== "online" ||
    !mac.settings?.profiles.some((profile) => {
      return profile.profileId === profileId;
    })
  ) {
    return;
  }
  const profileName = draft.name.trim();
  if (
    profileName &&
    set(applyMacSetting$, { action: "saveChromeName", profileId, profileName })
  ) {
    set(chromeDraft$, null);
  }
});

export const openMacAgent$ = command(
  ({ get }, connectionId: string, name: string) => {
    const mac = get(native$);
    if (mac?.computersAvailable && mac.supportsAgentViewer) {
      window.okouDesktop?.computer?.open("agent", connectionId, name);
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
    if (mac && canOpenViewer(mac, action, connectionId)) {
      if (action === "terminal" && sessionId) {
        if (mac.supportsTerminalSession) {
          window.okouDesktop?.computer?.open(
            "terminal",
            connectionId,
            sessionId,
          );
        }
      } else {
        window.okouDesktop?.computer?.open(action, connectionId);
      }
    }
  },
);
