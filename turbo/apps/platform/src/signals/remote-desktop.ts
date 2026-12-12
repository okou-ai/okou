import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state } from "ccstate";
import { uuid } from "zod";
import { accept } from "../lib/accept.ts";
import { now } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import {
  runDesktopClient,
  type DesktopClient,
  type DesktopPhase,
} from "./remote-desktop-client.ts";
import type { DesktopStats } from "./remote-desktop-stats.ts";
import { searchParams$, updateSearchParams$ } from "./route.ts";
import { onRef } from "./utils.ts";

export const desktopEnabled$ = computed(async (get) => {
  const switches = await get(featureSwitches$);
  return (
    switches[FeatureSwitchKey.RemoteDevices] &&
    switches[FeatureSwitchKey.BrowserRemoteDesktop]
  );
});

export const standaloneDesktopId$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("desktop")).data;
});

export const closeStandaloneDesktop$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  params.delete("desktop");
  set(updateSearchParams$, params);
});

export function desktopHref(id: string) {
  return "/connectors?scope=remote-control&desktop=" + encodeURIComponent(id);
}

export function createDesktopSignals() {
  const status$ = state<DesktopPhase>("connecting");
  const current$ = state<DesktopClient | undefined>(undefined);
  const attempt$ = state(0);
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
  const mount$ = onRef(
    command(
      async ({ set, get }, element: HTMLDivElement, signal: AbortSignal) => {
        const update = (status: DesktopPhase, client?: DesktopClient) => {
          if (signal.aborted) {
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
        const [response] = await Promise.allSettled([
          accept(
            get(apiClient$)(nodeTunnelContract).openDesktop({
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
        const expiresAt = issued.body.authorization.ticketExp * 1000;
        await runDesktopClient(
          issued.body,
          __OKOU_APP_VERSION__,
          element,
          signal,
          (phase, client) => {
            update(now() >= expiresAt ? "expired" : phase, client);
          },
        );
      },
    ),
  );
  return {
    mount$,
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
    generation$: computed((get) => {
      return get(attempt$);
    }),
    retry$: command(({ set }) => {
      set(attempt$, (n) => {
        return n + 1;
      });
    }),
    toggle$: command(({ get }) => {
      get(current$)?.control(get(status$) === "watching");
    }),
    login$: command(({ get }, form: HTMLFormElement) => {
      const values = new FormData(form);
      form.reset();
      get(current$)?.login(
        String(values.get("username") ?? ""),
        String(values.get("password") ?? ""),
      );
    }),
  };
}

export type DesktopSignals = ReturnType<typeof createDesktopSignals>;
export const standaloneDesktop = createDesktopSignals();
