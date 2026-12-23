import { command, computed, state } from "ccstate";
import { uuid } from "zod";
import { createResourceMonitor } from "./node-resources.ts";
import { createDesktopSignals } from "./remote-desktop.ts";
import { createTerminalSignals } from "./remote-terminal.ts";
import { searchParams$ } from "./route.ts";
import { onRef } from "./utils.ts";

export const directoryPanel$ = computed((get): SidebarTarget | null => {
  const params = get(searchParams$);
  const initial = params.get("panel");
  const connectionId = uuid().safeParse(params.get("connectionId")).data;
  return connectionId &&
    (initial === "dashboard" || initial === "desktop" || initial === "terminal")
    ? { initial, connectionId }
    : null;
});
export type NodeTab = "dashboard" | "terminal" | "desktop";

interface SidebarTarget {
  readonly connectionId: string;
  readonly initial: NodeTab;
}

function createNodePanel({ connectionId, initial }: SidebarTarget) {
  const tab$ = state<NodeTab>(initial);
  const terminalOpen$ = state(initial === "terminal");
  const desktopOpen$ = state(initial === "desktop");
  const dashboard = createResourceMonitor();
  const desktop = createDesktopSignals();
  const terminal = createTerminalSignals({
    dashboard,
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
      set(terminalOpen$, true);
      set(terminal.ensureSession$);
    }
  });
  return {
    connectionId,
    initial,
    dashboard,
    terminal,
    desktop,
    select$,
    tab$: computed((get) => {
      return get(tab$);
    }),
    terminalOpen$: computed((get) => {
      return get(terminalOpen$);
    }),
    desktopOpen$: computed((get) => {
      return get(desktopOpen$);
    }),
    disconnect$: command(({ set }) => {
      set(desktopOpen$, false);
      set(tab$, "dashboard");
    }),
  };
}

export type NodeSidebarSignals = ReturnType<typeof createNodePanel>;

// A slot can outlive many visits to the same computer. Each mounted sidebar
// owns one panel graph, including all three tabs and their session preferences.
export function createNodeSidebar() {
  const target$ = state<SidebarTarget | null>(null);
  const panel$ = computed((get) => {
    const target = get(target$);
    return target && createNodePanel(target);
  });
  const mount$ = onRef(
    command(({ get, set }, host: HTMLElement, signal: AbortSignal) => {
      const { connectionId, tab } = host.dataset;
      if (
        !connectionId ||
        (tab !== "terminal" && tab !== "desktop" && tab !== "dashboard")
      ) {
        return;
      }
      set(target$, { connectionId, initial: tab });
      signal.addEventListener(
        "abort",
        () => {
          set(target$, null);
          // Drop the cached graph even if React already unsubscribed.
          get(panel$);
        },
        { once: true },
      );
    }),
  );
  return { panel$, mount$ };
}

export type NodeSidebarSlot = ReturnType<typeof createNodeSidebar>;
export const directoryNode = createNodeSidebar();
export const workspaceNode = createNodeSidebar();
