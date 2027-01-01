import { createViewerStream, type Viewer } from "./viewer-stream.ts";
import { openMacViewer$ } from "./desktop-computer.ts";
import { standaloneAgent } from "./remote-agent.ts";
import { standaloneTerminal } from "./remote-terminal.ts";
import { openBrowserStream$ } from "./open-browser-stream.ts";
import type {
  ClipboardOperation,
  ClipboardAction,
  ClipboardControls,
} from "../lib/desktop/clipboard.ts";
import type { PrivacyStyle } from "../lib/desktop/privacy.ts";
import { authenticatedSessionGuard$ } from "./auth.ts";
import { reverifyWithPrompt$ } from "./reverification.ts";

import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { timeout } from "signal-timers";
import { uuid } from "zod";

import {
  runDesktopClient,
  type CaptureHeight,
  type DesktopClient,
  type DesktopPhase,
  type DisplayMenu,
} from "./remote-desktop-client.ts";
import type { DesktopStats } from "./remote-desktop-stats.ts";
import { workspaceModeEnabled$ } from "./external/feature-switch.ts";
import { ROUTES } from "./route-paths.ts";
import {
  detachedNavigateTo$,
  searchParams$,
  updateSearchParams$,
} from "./route.ts";
import { resetSignal } from "./utils.ts";

export const standaloneDesktopId$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("desktop")).data;
});

export const closeRemotePanel$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  set(standaloneDesktop.close$);
  set(standaloneTerminal.close$);
  set(standaloneAgent.close$);
  params.delete("desktop");
  params.delete("terminal");
  params.delete("localAgent");
  params.delete("session");
  if (get(workspaceModeEnabled$)) {
    set(detachedNavigateTo$, ROUTES.computers, { searchParams: params });
  } else {
    set(updateSearchParams$, params);
  }
});

export const confirmMacViewer$ = command(
  (
    { set },
    action: "terminal" | "desktop",
    deviceId: string,
    sessionId?: string,
  ) => {
    if (set(openMacViewer$, action, deviceId, sessionId)) {
      set(closeRemotePanel$);
    }
  },
);

export function desktopHref(id: string) {
  return "/connectors?scope=remote-control&desktop=" + encodeURIComponent(id);
}

// Forget confirmed choices with the owning store. Never assume a new stream is covered.
const privacyByComputer$ = state<ReadonlyMap<string, PrivacyStyle>>(new Map());

export const forgetComputerPrivacy$ = command(
  ({ get, set }, ids: readonly string[]) => {
    const choices = new Map(get(privacyByComputer$));
    for (const id of ids) {
      choices.delete(id);
    }
    set(privacyByComputer$, choices);
  },
);

interface CapturePreference {
  readonly deviceId: string;
  readonly resolution: CaptureHeight;
  readonly watching: boolean;
}

interface DesktopView {
  status: DesktopPhase;
  client?: DesktopClient;
}

function createPhaseUpdate(view$: State<DesktopView>) {
  const resetConfirmation$ = resetSignal();
  return command(({ get, set }, view: DesktopView, signal: AbortSignal) => {
    const { status } = view;
    const previous = get(view$).status;
    if (typeof status === "object" && status.kind === "confirm") {
      timeout(
        () => {
          status.answer(false);
        },
        60_000,
        { signal: set(resetConfirmation$, signal) },
      );
    } else if (typeof previous === "object" && previous.kind === "confirm") {
      set(resetConfirmation$);
    }
    set(view$, view);
  });
}

interface DesktopSession {
  active$?: Computed<boolean>;
  view$: State<DesktopView>;
  preference$: State<CapturePreference | undefined>;
  syncClipboard$: Command<void, []>;
  displays$: State<DisplayMenu | undefined>;
  stats$: State<DesktopStats | null>;
}

function createDesktopSession(options: DesktopSession) {
  const { view$, preference$, syncClipboard$, displays$ } = options;
  const updatePhase$ = createPhaseUpdate(view$);
  const resetSurface$ = resetSignal();
  const connect$ = command(
    async (
      { set, get },
      { element, deviceId, passive, stop }: Viewer,
      signal: AbortSignal,
    ) => {
      element.className =
        "flex size-full items-center justify-center [container-type:size]";
      const update = (status: DesktopPhase, client?: DesktopClient) => {
        if (signal.aborted) {
          return;
        }
        if (
          status === "controlling" &&
          client &&
          options.active$ &&
          !get(options.active$)
        ) {
          client.control(false);
          return;
        }
        if (!client) {
          set(displays$, undefined);
        }
        set(updatePhase$, { status, client }, signal);
        set(syncClipboard$);
      };
      update("connecting");
      signal.addEventListener(
        "abort",
        () => {
          if (get(view$).client) {
            set(view$, { status: "disconnected" });
          }
          set(displays$, undefined);
          set(options.stats$, null);
          set(syncClipboard$);
        },
        { once: true },
      );
      let failure: DesktopPhase = "denied";
      const connect = async () => {
        const verified = await set(
          reverifyWithPrompt$,
          passive ? "silent" : null,
          signal,
        );
        signal.throwIfAborted();
        if (!verified) {
          return;
        }
        failure = "connectionFailed";
        // Replacing the session can retire the tunnel while the viewer stays mounted.
        const assertCurrent = await get(authenticatedSessionGuard$);
        signal.throwIfAborted();
        assertCurrent();
        const issued = await set(
          openBrowserStream$,
          deviceId,
          "desktop",
          signal,
        );
        signal.throwIfAborted();
        if (issued.status !== 200) {
          if (issued.body.error.code === "HOST_UNSUPPORTED") {
            update("unsupported");
          } else if (issued.body.error.code === "HOST_OFFLINE") {
            update("offline");
          } else {
            update(issued.status === 403 ? "denied" : "connectionFailed");
          }
          return;
        }
        const saved = get(preference$);
        const preference = saved?.deviceId === deviceId ? saved : undefined;
        await runDesktopClient(
          {
            ...issued.body,
            resetSurface() {
              return set(resetSurface$, signal);
            },
            savedPrivacy: get(privacyByComputer$).get(deviceId),
            rememberPrivacy(style) {
              if (signal.aborted) {
                return;
              }
              const choices = new Map(get(privacyByComputer$));
              if (style === "off") {
                choices.delete(deviceId);
              } else {
                choices.set(deviceId, style);
              }
              set(privacyByComputer$, choices);
            },
            stats(value) {
              set(options.stats$, value);
            },
            displays(catalog) {
              if (!signal.aborted) {
                set(displays$, catalog);
              }
            },
            watching: passive || (preference?.watching ?? false),
            resolution: preference?.resolution ?? 1080,
          },
          element,
          { lifetime: signal, stop },
          update,
        ).finally(assertCurrent);
      };
      await connect().finally(() => {
        // Once admitted, the desktop client owns the terminal phase.
        if (!signal.aborted && get(view$).status === "connecting") {
          update(failure);
        }
      });
    },
  );
  return createViewerStream(connect$, !!options.active$);
}

function createClipboardSignals(view$: State<DesktopView>) {
  const reset$ = resetSignal();
  const controls$ = state<ClipboardControls | undefined>(undefined);
  const operation$ = state<ClipboardOperation>(null);
  const percent$ = state(0);

  // Cancelling replaces just the side stream for the current controller.
  const syncClipboard$ = command(({ get, set }) => {
    const owner = set(reset$);
    set(controls$, undefined);
    set(operation$, null);
    const { status, client } = get(view$);
    if (status !== "controlling") {
      return;
    }
    client?.clipboard(owner, {
      ready(controls) {
        if (!owner.aborted) {
          set(controls$, controls);
        }
      },
      publish(operation) {
        if (!owner.aborted) {
          set(percent$, 0);
          set(operation$, operation);
        }
      },
      progress(percent) {
        if (!owner.aborted) {
          set(percent$, percent);
        }
      },
    });
  });
  return {
    syncClipboard$,
    clipboardOperation$: computed((get) => {
      return get(operation$);
    }),
    clipboardProgress$: computed((get) => {
      return get(percent$);
    }),
    clipboardConnected$: computed((get) => {
      return get(controls$) !== undefined;
    }),
    restartClipboard$: syncClipboard$,
    confirmClipboard$: command(({ get }, action: ClipboardAction) => {
      return get(controls$)?.confirm(action);
    }),
    dismissNotice$: command(({ get, set }) => {
      get(controls$)?.dismiss();
      set(operation$, null);
    }),
  };
}

export function createDesktopSignals(active$?: Computed<boolean>) {
  const view$ = state<DesktopView>({ status: "connecting" });
  const current$ = computed((get) => {
    return get(view$).client;
  });
  const displays$ = state<DisplayMenu | undefined>(undefined);
  const resolution$ = computed((get) => {
    return get(displays$)?.resolution ?? get(current$)?.resolution;
  });
  const preference$ = state<CapturePreference | undefined>(undefined);
  const { syncClipboard$, ...clipboard } = createClipboardSignals(view$);
  const stats$ = state<DesktopStats | null>(null);
  const session = createDesktopSession({
    active$,
    view$,
    preference$,
    syncClipboard$,
    displays$,
    stats$,
  });
  return {
    ...session,
    displays$: computed((get) => {
      return get(displays$);
    }),
    selectDisplay$: command(({ get }, id: number) => {
      get(current$)?.selectDisplay(id);
    }),
    ...clipboard,
    stats$: computed((get) => {
      return get(stats$);
    }),
    phase$: computed((get) => {
      return get(view$).status;
    }),
    resolution$,
    selectPrivacy$: command(({ get }, style: PrivacyStyle) => {
      get(current$)?.selectPrivacy(style);
    }),
    selectResolution$: command(
      ({ get, set }, deviceId: string, resolution: CaptureHeight) => {
        const client = get(current$);
        if (!client || get(resolution$) === resolution) {
          return;
        }
        const result = client.changeResolution(resolution);
        if (result === "busy") {
          return;
        }
        set(preference$, {
          deviceId,
          resolution,
          watching: get(view$).status === "watching",
        });
        if (result === "reconnect") {
          set(session.retry$);
        }
      },
    ),
    higherResolution$: computed((get) => {
      const preference = get(preference$);
      return preference && preference.resolution !== 1080
        ? preference.deviceId
        : undefined;
    }),
    retry1080p$: command(({ get, set }) => {
      const preference = get(preference$);
      if (preference) {
        set(preference$, { ...preference, resolution: 1080 });
        set(session.retry$);
      }
    }),
    answerHandoff$: command(({ get }, accepted: boolean) => {
      const phase = get(view$).status;
      if (typeof phase === "object" && phase.kind === "confirm") {
        phase.answer(accepted);
      }
    }),
    toggle$: command(({ get }) => {
      get(current$)?.control(get(view$).status === "watching");
    }),
  };
}

export type DesktopSignals = ReturnType<typeof createDesktopSignals>;
export const standaloneDesktop = createDesktopSignals();
