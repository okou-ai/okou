import { thisMac$ } from "./desktop-computer.ts";
import { panelCollapsed$ } from "./chat-page/panel-location.ts";
import { panelSearchParams$, replacePanelParams$ } from "./route.ts";
import { command, computed, state } from "ccstate";
import { projects$ } from "./projects/projects.ts";
import { uuid } from "zod";
import { createResourceMonitor } from "./node-resources.ts";
import { createDesktopSignals } from "./remote-desktop.ts";
import { createAgentPanel } from "./remote-agent.ts";
import { createTerminalSignals } from "./remote-terminal.ts";
import { createViewerFullscreenSignals } from "./viewer-fullscreen.ts";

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

function createNodePanel() {
  const tab$ = computed((get) => {
    return get(remotePanel$)?.type;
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
    const connectionId = get(remotePanel$)?.connectionId;
    const project = get(projects$).find((item) => {
      return item.id === id && item.connectionId === connectionId;
    });
    return project?.path ?? undefined;
  });
  const dashboard = createResourceMonitor("sidebar");
  const desktop = createDesktopSignals();
  const agent = createAgentPanel("sidebar", cwd$);
  const terminal = createTerminalSignals({
    cwd$,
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
    fullscreen: createViewerFullscreenSignals(
      computed((get) => {
        return get(agent.dialog$) !== null;
      }),
      // In-page expansion changes the terminal grid without a native fullscreenchange.
      command(({ get, set }) => {
        if (get(tab$) === "agent") {
          set(agent.resize$);
        } else if (get(tab$) === "terminal") {
          set(terminal.resize$);
        }
      }),
    ),
    setup$: command(async ({ get, set }, signal: AbortSignal) => {
      const id = get(remotePanel$)?.connectionId;
      if (!id) {
        return;
      }
      signal.addEventListener(
        "abort",
        () => {
          set(desktopOpen$, false);
          set(desktop.resetPreference$);
        },
        { once: true },
      );
      await set(dashboard.start$, id, signal);
    }),
    dashboard,
    terminal,
    desktop,
    select$,
    agent,
    tab$,
    agentOpen$: computed((get) => {
      return get(tab$) === "agent" && !get(panelCollapsed$);
    }),
    terminalOpen$: computed((get) => {
      // A folded deep link must not start a shell. Keep an existing session alive.
      return (
        get(terminal.opened$) ||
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

export const nodePanel = createNodePanel();

export const syncNodePanel$ = command(
  ({ get, set }, selectionChanged: boolean, signal: AbortSignal) => {
    const target = get(remotePanel$);
    if (!target) {
      return;
    }
    if (get(nodePanel.agentOpen$)) {
      set(nodePanel.agent.sync$, target.connectionId, selectionChanged, signal);
    } else {
      set(nodePanel.agent.close$);
    }
    if (
      target.type === "terminal" &&
      get(thisMac$) === undefined &&
      !get(panelCollapsed$)
    ) {
      set(nodePanel.terminal.sync$, target.connectionId, signal);
    }
  },
);
