import { command, computed, state } from "ccstate";
import { projects$ } from "./projects/projects.ts";
import { uuid } from "zod";
import { createResourceMonitor } from "./node-resources.ts";
import { createDesktopSignals } from "./remote-desktop.ts";
import { createTerminalSignals } from "./remote-terminal.ts";
import {
  searchParams$,
  replaceSearchParams$,
  historyState$,
  hash$,
} from "./route.ts";
import { rootVersion$ } from "./root-signal.ts";

export const remotePanel$ = computed((get): RemotePanelTarget | null => {
  const params = get(searchParams$);
  const type = params.get("panel");
  const connectionId = uuid().safeParse(params.get("connectionId")).data;
  return connectionId &&
    (type === "dashboard" || type === "desktop" || type === "terminal")
    ? { type, connectionId }
    : null;
});
export type NodeTab = "dashboard" | "terminal" | "desktop";

interface RemotePanelTarget {
  readonly connectionId: string;
  readonly type: NodeTab;
}

function createNodePanel(connectionId: string) {
  const tab$ = computed((get) => {
    const target = get(remotePanel$);
    return target?.connectionId === connectionId ? target.type : null;
  });
  const switchTab$ = command(({ get, set }, tab: NodeTab) => {
    if (!get(tab$) || tab === get(tab$)) {
      return;
    }
    const params = new URLSearchParams(get(searchParams$));
    params.set("panel", tab);
    set(replaceSearchParams$, params, get(historyState$), get(hash$));
  });
  const terminalOpen$ = state(false);
  const desktopOpen$ = state(false);
  const cwd$ = computed((get) => {
    const id = get(searchParams$).get("projectId");
    if (!id) {
      return undefined;
    }
    const project = get(projects$).find((item) => {
      return item.id === id && item.connectionId === connectionId;
    });
    return project?.path ?? undefined;
  });
  const dashboard = createResourceMonitor();
  const desktop = createDesktopSignals();
  const terminal = createTerminalSignals({
    dashboard,
    active$: computed((get) => {
      return get(tab$) === "terminal";
    }),
    empty$: command(({ get, set }) => {
      if (get(tab$) === "terminal") {
        set(switchTab$, "dashboard");
      }
    }),
  });
  const select$ = command(({ get, set }, next: NodeTab) => {
    const previous = get(tab$);
    if (previous === "terminal" || next === "terminal") {
      set(terminalOpen$, true);
    }
    if (next === "desktop" || previous === "desktop") {
      set(desktopOpen$, true);
    }
    if (next !== "desktop" && get(desktop.phase$) === "controlling") {
      set(desktop.toggle$);
    }
    set(switchTab$, next);
    if (next === "terminal") {
      set(terminal.ensureSession$);
    }
  });
  return {
    connectionId,
    dashboard,
    terminal,
    desktop,
    select$,
    cwd$,
    tab$,
    terminalOpen$: computed((get) => {
      return get(terminalOpen$);
    }),
    desktopOpen$: computed((get) => {
      return get(desktopOpen$);
    }),
    disconnect$: command(({ set }) => {
      set(desktopOpen$, false);
      set(switchTab$, "dashboard");
    }),
  };
}

export type NodeSidebarSignals = ReturnType<typeof createNodePanel>;

// The three device tabs share one connection for the selected computer.
const selectedConnectionId$ = computed((get) => {
  return get(remotePanel$)?.connectionId;
});
export const nodePanel$ = computed((get) => {
  get(rootVersion$);
  const id = get(selectedConnectionId$);
  return id ? createNodePanel(id) : null;
});
