import type { ClipboardNotice } from "../lib/desktop/clipboard.ts";
import { reverify$ } from "./reverification.ts";
import { prepareTrickle } from "@okouai/core/node-tunnel/trickle";
import { rtcSignaling$ } from "./realtime.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { command, computed, state, type State } from "ccstate";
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

const requestDesktopPairing$ = command(
  (
    { get },
    connectionId: string,
    rtcSession: string | undefined,
    signal: AbortSignal,
  ) => {
    return accept(
      get(apiClient$)(nodeTunnelContract).openDesktop({
        query: { screen: "native", rtcSession },
        body: { connectionId },
        fetchOptions: { signal },
      }),
      [200, 400, 403, 404, 409, 503],
      signal,
      { showErrorToast: false },
    );
  },
);

interface CapturePreference {
  readonly connectionId: string;
  readonly resolution: CaptureHeight;
  readonly watching: boolean;
}

function desktopMount(
  status$: State<DesktopPhase>,
  current$: State<DesktopClient | undefined>,
  preference$: State<CapturePreference | undefined>,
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
        };
        update("connecting");
        signal.addEventListener(
          "abort",
          () => {
            set(current$, undefined);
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
        using rtc = prepareTrickle(get(rtcSignaling$), signal);
        const [response] = await Promise.allSettled([
          set(requestDesktopPairing$, connectionId, rtc?.session, signal),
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
        const expiresAt = issued.body.authorization.ticketExp * 1000;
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
  const notice$ = state<ClipboardNotice | null>(null);
  const clipboardGeneration$ = state(0);
  const clipboard$ = onRef(
    command(
      async ({ get, set }, _host: HTMLDivElement, signal: AbortSignal) => {
        const client = get(current$);
        if (!client || get(status$) !== "controlling") {
          return;
        }
        signal.addEventListener(
          "abort",
          () => {
            set(notice$, null);
          },
          { once: true },
        );
        // Do not open a second stream for a ref replaced during this commit.
        await Promise.resolve();
        signal.throwIfAborted();
        await client.clipboard(signal, (notice) => {
          if (!signal.aborted) {
            set(notice$, notice);
          }
        });
      },
    ),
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
    mount$: desktopMount(status$, current$, preference$),
    clipboard$,
    notice$: computed((get) => {
      return get(notice$);
    }),
    clipboardGeneration$: computed((get) => {
      return get(clipboardGeneration$);
    }),
    cancelTransfer$: command(({ set }) => {
      set(clipboardGeneration$, (n) => {
        return n + 1;
      });
    }),
    dismissNotice$: command(({ set }) => {
      set(notice$, null);
    }),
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
    retry$,
    toggle$: command(({ get }) => {
      get(current$)?.control(get(status$) === "watching");
    }),
  };
}

export type DesktopSignals = ReturnType<typeof createDesktopSignals>;
export const standaloneDesktop = createDesktopSignals();
