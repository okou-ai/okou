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
import { reverify$ } from "./reverification.ts";

import { command, computed, state, type Command, type State } from "ccstate";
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
import { onRef, resetSignal } from "./utils.ts";

export const standaloneDesktopId$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("desktop")).data;
});

export const closeRemotePanel$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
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
    connectionId: string,
    sessionId?: string,
  ) => {
    if (set(openMacViewer$, action, connectionId, sessionId)) {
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
  readonly connectionId: string;
  readonly resolution: CaptureHeight;
  readonly watching: boolean;
}

function createPhaseUpdate(status$: State<DesktopPhase>) {
  const resetConfirmation$ = resetSignal();
  return command(({ get, set }, status: DesktopPhase, signal: AbortSignal) => {
    const previous = get(status$);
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
    set(status$, status);
  });
}

function desktopMount(
  status$: State<DesktopPhase>,
  current$: State<DesktopClient | undefined>,
  preference$: State<CapturePreference | undefined>,
  syncClipboard$: Command<void, []>,
  displays$: State<DisplayMenu | undefined>,
) {
  const resetSession$ = resetSignal();
  const updatePhase$ = createPhaseUpdate(status$);
  const resetSurface$ = resetSignal();
  return onRef(
    command(
      async ({ set, get }, element: HTMLDivElement, signal: AbortSignal) => {
        const update = (status: DesktopPhase, client?: DesktopClient) => {
          if (signal.aborted) {
            return;
          }
          if (
            status === "controlling" &&
            client &&
            element.closest("[hidden], [inert]")
          ) {
            client.control(false);
            return;
          }
          if (!client) {
            set(displays$, undefined);
          }
          set(current$, client);
          set(updatePhase$, status, signal);
          set(syncClipboard$);
        };
        update("connecting");
        signal.addEventListener(
          "abort",
          () => {
            set(current$, undefined);
            set(status$, "connecting");
            set(displays$, undefined);
            set(syncClipboard$);
          },
          { once: true },
        );
        const connectionId = element.dataset.connectionId;
        if (!connectionId) {
          return;
        }
        let failure: DesktopPhase = "denied";
        const connect = async () => {
          const verified = await set(reverify$, signal);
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
            connectionId,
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
          const lifetime = set(resetSession$, signal);
          const saved = get(preference$);
          const preference =
            saved?.connectionId === connectionId ? saved : undefined;
          await runDesktopClient(
            {
              ...issued.body,
              resetSurface() {
                return set(resetSurface$, lifetime);
              },
              savedPrivacy: get(privacyByComputer$).get(connectionId),
              rememberPrivacy(style) {
                if (lifetime.aborted) {
                  return;
                }
                const choices = new Map(get(privacyByComputer$));
                if (style === "off") {
                  choices.delete(connectionId);
                } else {
                  choices.set(connectionId, style);
                }
                set(privacyByComputer$, choices);
              },
              displays(catalog) {
                if (!lifetime.aborted) {
                  set(displays$, catalog);
                }
              },
              watching: preference?.watching ?? false,
              resolution: preference?.resolution ?? 1080,
            },
            element,
            {
              lifetime,
              stop() {
                if (!lifetime.aborted) {
                  set(resetSession$, signal);
                }
              },
            },
            update,
          ).finally(assertCurrent);
        };
        await connect().finally(() => {
          // Once admitted, the desktop client owns the terminal phase.
          signal.throwIfAborted();
          if (get(status$) === "connecting") {
            update(failure);
          }
        });
      },
    ),
  );
}

function createClipboardSignals(
  current$: State<DesktopClient | undefined>,
  status$: State<DesktopPhase>,
) {
  const reset$ = resetSignal();
  const controls$ = state<ClipboardControls | undefined>(undefined);
  const operation$ = state<ClipboardOperation>(null);
  const percent$ = state(0);

  // Cancelling replaces just the side stream for the current controller.
  const syncClipboard$ = command(({ get, set }) => {
    const owner = set(reset$);
    set(controls$, undefined);
    set(operation$, null);
    if (get(status$) !== "controlling") {
      return;
    }
    get(current$)?.clipboard(owner, {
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

export function createDesktopSignals() {
  const status$ = state<DesktopPhase>("connecting");
  const current$ = state<DesktopClient | undefined>(undefined);
  const displays$ = state<DisplayMenu | undefined>(undefined);
  const resolution$ = computed((get) => {
    return get(displays$)?.resolution ?? get(current$)?.resolution;
  });
  const attempt$ = state(0);
  const preference$ = state<CapturePreference | undefined>(undefined);
  const retry$ = command(({ set }) => {
    set(attempt$, (n) => {
      return n + 1;
    });
  });
  const { syncClipboard$, ...clipboard } = createClipboardSignals(
    current$,
    status$,
  );
  const stats$ = state<DesktopStats | null>(null);
  const statsHost$ = state<HTMLDivElement | null>(null);
  const monitor$ = onRef(
    command(({ get, set }, host: HTMLDivElement, signal: AbortSignal) => {
      set(statsHost$, host);
      get(current$)?.monitor(signal, (stats) => {
        set(stats$, stats);
      });
      signal.addEventListener(
        "abort",
        () => {
          set(statsHost$, null);
          set(stats$, null);
        },
        { once: true },
      );
    }),
  );
  return {
    resetPreference$: command(({ set }) => {
      set(preference$, undefined);
    }),
    mount$: desktopMount(
      status$,
      current$,
      preference$,
      syncClipboard$,
      displays$,
    ),
    displays$: computed((get) => {
      return get(displays$);
    }),
    selectDisplay$: command(({ get }, id: number) => {
      get(current$)?.selectDisplay(id);
    }),
    ...clipboard,
    monitor$,
    stats$: computed((get) => {
      return get(stats$);
    }),
    statsHost$: computed((get) => {
      return get(statsHost$);
    }),
    phase$: computed((get) => {
      return get(status$);
    }),
    resolution$,
    selectPrivacy$: command(({ get }, style: PrivacyStyle) => {
      get(current$)?.selectPrivacy(style);
    }),
    selectResolution$: command(
      ({ get, set }, connectionId: string, resolution: CaptureHeight) => {
        const client = get(current$);
        if (!client || get(resolution$) === resolution) {
          return;
        }
        const result = client.changeResolution(resolution);
        if (result === "busy") {
          return;
        }
        set(preference$, {
          connectionId,
          resolution,
          watching: get(status$) === "watching",
        });
        if (result === "reconnect") {
          set(retry$);
        }
      },
    ),
    generation$: computed((get) => {
      return get(attempt$);
    }),
    higherResolution$: computed((get) => {
      const preference = get(preference$);
      return preference && preference.resolution !== 1080
        ? preference.connectionId
        : undefined;
    }),
    retry1080p$: command(({ get, set }) => {
      const preference = get(preference$);
      if (preference) {
        set(preference$, { ...preference, resolution: 1080 });
        set(retry$);
      }
    }),
    retry$,
    answerHandoff$: command(({ get }, accepted: boolean) => {
      const phase = get(status$);
      if (typeof phase === "object" && phase.kind === "confirm") {
        phase.answer(accepted);
      }
    }),
    toggle$: command(({ get }) => {
      get(current$)?.control(get(status$) === "watching");
    }),
  };
}

export type DesktopSignals = ReturnType<typeof createDesktopSignals>;
export const standaloneDesktop = createDesktopSignals();
