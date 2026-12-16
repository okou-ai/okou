import { pairBrowserStream$ } from "./pair-browser-stream.ts";
import type {
  ClipboardOperation,
  ClipboardAction,
  ClipboardControls,
} from "../lib/desktop/clipboard.ts";
import { reverify$ } from "./reverification.ts";
import { prepareTrickle } from "@okouai/core/node-tunnel/trickle";
import { rtcSignaling$ } from "./realtime.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { command, computed, state, type Command, type State } from "ccstate";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import {
  runDesktopClient,
  type CaptureHeight,
  type DesktopClient,
  type DesktopPhase,
} from "./remote-desktop-client.ts";
import type { DesktopStats } from "./remote-desktop-stats.ts";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import { onRef, resetSignal } from "./utils.ts";

export const standaloneDesktopId$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("desktop")).data;
});

export const remoteSidebar$ = computed((get) => {
  return get(searchParams$).get("sidebar") === "1";
});
export const closeRemotePanel$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  params.delete("node");
  params.delete("desktop");
  params.delete("terminal");
  params.delete("session");
  params.delete("sidebar");
  set(updateSearchParams$, params);
});

export function desktopHref(id: string) {
  return "/connectors?scope=remote-control&desktop=" + encodeURIComponent(id);
}

interface CapturePreference {
  readonly connectionId: string;
  readonly resolution: CaptureHeight;
  readonly watching: boolean;
}

function desktopMount(
  status$: State<DesktopPhase>,
  current$: State<DesktopClient | undefined>,
  preference$: State<CapturePreference | undefined>,
  syncClipboard$: Command<void, []>,
) {
  const resetSession$ = resetSignal();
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
            element.closest("[hidden]")
          ) {
            client.control(false);
            return;
          }
          set(current$, client);
          set(status$, status);
          set(syncClipboard$);
        };
        update("connecting");
        signal.addEventListener(
          "abort",
          () => {
            set(current$, undefined);
            set(syncClipboard$);
          },
          { once: true },
        );
        const connectionId = element.dataset.connectionId;
        if (!connectionId) {
          return;
        }
        const [verification] = await Promise.allSettled([
          set(reverify$, signal),
        ]);
        signal.throwIfAborted();
        if (verification.status === "rejected") {
          update("denied");
          return;
        }
        const [pair] = await Promise.allSettled([
          set(pairBrowserStream$, connectionId, "desktop", signal),
        ]);
        signal.throwIfAborted();
        if (pair.status === "rejected") {
          update("connectionFailed");
          return;
        }
        using rtc = pair.value
          ? undefined
          : prepareTrickle(get(rtcSignaling$), signal);
        const [response] = await Promise.allSettled([
          pair.value ??
            accept(
              get(apiClient$)(nodeTunnelContract).openDesktop({
                query: {
                  rtcSocket: globalThis.RTCPeerConnection ? "1" : undefined,
                  screen: "native",
                  rtcSession: rtc?.session,
                },
                body: { connectionId },
                fetchOptions: { signal },
              }),
              [200, 400, 403, 404, 409, 503],
              signal,
              { showErrorToast: false },
            ),
        ]);
        signal.throwIfAborted();
        if (response.status === "rejected") {
          update("connectionFailed");
          return;
        }
        const issued = response.value;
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
        const expiresAt =
          "paired" in issued.body
            ? now() + issued.body.lifetimeMs
            : issued.body.authorization.ticketExp * 1000;
        const lifetime = set(resetSession$, signal);
        const preference = get(preference$);
        await runDesktopClient(
          {
            ...issued.body,
            rtc,
            watching:
              preference?.connectionId === connectionId && preference.watching,
            resolution:
              preference?.connectionId === connectionId
                ? preference.resolution
                : 0,
          },
          __OKOU_APP_VERSION__,
          element,
          {
            lifetime,
            stop() {
              if (!lifetime.aborted) {
                set(resetSession$, signal);
              }
            },
          },
          (phase, client) => {
            update(now() >= expiresAt ? "expired" : phase, client);
          },
        );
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
    mount$: desktopMount(status$, current$, preference$, syncClipboard$),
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
    resolution$: computed((get) => {
      return get(current$)?.resolution;
    }),
    selectResolution$: command(
      ({ get, set }, connectionId: string, resolution: CaptureHeight) => {
        const current = get(current$)?.resolution;
        if (current === undefined || current === resolution) {
          return;
        }
        set(preference$, {
          connectionId,
          resolution,
          watching: get(status$) === "watching",
        });
        set(retry$);
      },
    ),
    generation$: computed((get) => {
      return get(attempt$);
    }),
    manualResolution$: computed((get) => {
      const preference = get(preference$);
      return preference?.resolution ? preference.connectionId : undefined;
    }),
    retryAutomatic$: command(({ get, set }) => {
      const preference = get(preference$);
      if (preference) {
        set(preference$, { ...preference, resolution: 0 });
        set(retry$);
      }
    }),
    retry$,
    toggle$: command(({ get }) => {
      get(current$)?.control(get(status$) === "watching");
    }),
  };
}

export type DesktopSignals = ReturnType<typeof createDesktopSignals>;
export const standaloneDesktop = createDesktopSignals();
