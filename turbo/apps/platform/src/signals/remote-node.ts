import { panelCollapsed$ } from "./chat-page/panel-location.ts";
import { panelSearchParams$, replacePanelParams$ } from "./route.ts";
import { command, computed, state } from "ccstate";
import { projects$ } from "./projects/projects.ts";
import { uuid } from "zod";
import { createResourceMonitor } from "./node-resources.ts";
import { createDesktopSignals } from "./remote-desktop.ts";
import { createAgentSignals } from "./remote-agent.ts";
import { createTerminalSignals } from "./remote-terminal.ts";
import { rootVersion$ } from "./root-signal.ts";

export const remotePanel$ = computed((get): RemotePanelTarget | null => {
  const params = get(panelSearchParams$);
  const type = params.get("pnl_type");
  const connectionId = uuid().safeParse(params.get("pnl_connectionId")).data;
  return connectionId &&
    (type === "dashboard" ||
      type === "desktop" ||
      type === "terminal" ||
      type === "agent")
    ? { type, connectionId }
    : null;
});
export type NodeTab = "dashboard" | "terminal" | "desktop" | "agent";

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
    const params = new URLSearchParams(get(panelSearchParams$));
    params.set("pnl_type", tab);
    set(replacePanelParams$, params);
  });
  const desktopOpen$ = state(false);
  const cwd$ = computed((get) => {
    const id = get(panelSearchParams$).get("pnl_projectId");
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
  const agent = createAgentSignals(connectionId);
  const terminal = createTerminalSignals({
    cwd$,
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
    agent,
    dashboard,
    terminal,
    desktop,
    select$,
    cwd$,
    tab$,
    agentOpen$: computed((get) => {
      return get(tab$) === "agent" && !get(panelCollapsed$);
    }),
    terminalOpen$: computed((get) => {
      // A folded deep link must not start a shell. Keep an existing session alive.
      return (
        get(terminal.retained$) ||
        (get(tab$) === "terminal" && !get(panelCollapsed$))
      );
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

// The device tabs share one connection for the selected computer.
const selectedConnectionId$ = computed((get) => {
  return get(remotePanel$)?.connectionId;
});
export const nodePanel$ = computed((get) => {
  get(rootVersion$);
  const id = get(selectedConnectionId$);
  return id ? createNodePanel(id) : null;
});

export const syncNodePanel$ = command(({ get, set }, signal: AbortSignal) => {
  const panel = get(nodePanel$);
  if (!panel) {
    return;
  }
  if (get(panel.agentOpen$)) {
    set(panel.agent.sync$, signal);
  } else {
    set(panel.agent.close$);
  }
  if (get(panel.tab$) === "terminal" && !get(panelCollapsed$)) {
    set(panel.terminal.sync$, panel.connectionId, signal);
  } else if (!get(panel.terminal.retained$)) {
    set(panel.terminal.close$);
  }
});
