import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state } from "ccstate";
import { uuid } from "zod";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { createDesktopSignals } from "./remote-desktop.ts";
import { createTerminalSignals } from "./remote-terminal.ts";
import { searchParams$ } from "./route.ts";
import { onRef } from "./utils.ts";

export const nodeSidebarEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.RemoteNodeSidebar];
});
export const computerSidebarEnabled$ = computed(async (get) => {
  const features = await get(featureSwitches$);
  return (
    features[FeatureSwitchKey.RemoteNodeSidebar] ||
    features[FeatureSwitchKey.Computers]
  );
});
export const dashboardConnection$ = computed((get) => {
  return uuid().safeParse(get(searchParams$).get("node")).data;
});
export type NodeTab = "dashboard" | "terminal" | "desktop";

export function createNodeSidebar() {
  const owner$ = state<string | undefined>(undefined);
  const tab$ = state<NodeTab | undefined>(undefined);
  const desktopOpen$ = state(false);
  const desktop = createDesktopSignals();
  const terminal = createTerminalSignals({
    active$: computed((get) => {
      return get(tab$) === "terminal";
    }),
    empty$: command(({ get, set }) => {
      if (get(tab$) === "terminal") {
        set(tab$, "dashboard");
      }
    }),
  });
  const select$ = command(({ get, set }, next: NodeTab) => {
    if (next === "desktop") {
      set(desktopOpen$, true);
    } else if (get(desktop.phase$) === "controlling") {
      set(desktop.toggle$);
    }
    set(tab$, next);
    if (next === "terminal") {
      set(terminal.openFirst$);
    }
  });
  return {
    terminal,
    desktop,
    select$,
    owner$: computed((get) => {
      return get(owner$);
    }),
    tab$: computed((get) => {
      return get(tab$);
    }),
    desktopOpen$: computed((get) => {
      return get(desktopOpen$);
    }),
    disconnect$: command(({ set }) => {
      set(desktopOpen$, false);
      set(tab$, "dashboard");
    }),
    mount$: onRef(
      command(({ set }, host: HTMLElement, signal: AbortSignal) => {
        const initial = host.dataset.tab;
        set(owner$, host.dataset.owner);
        set(
          tab$,
          initial === "desktop" || initial === "terminal"
            ? initial
            : "dashboard",
        );
        set(desktopOpen$, initial === "desktop");
        signal.addEventListener(
          "abort",
          () => {
            set(owner$, undefined);
            set(tab$, undefined);
            set(desktopOpen$, false);
          },
          { once: true },
        );
      }),
    ),
  };
}
export type NodeSidebarSignals = ReturnType<typeof createNodeSidebar>;
export const directoryNode = createNodeSidebar();
export const workspaceNode = createNodeSidebar();
