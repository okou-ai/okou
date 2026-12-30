import { canOpenViewer, thisMac$ } from "./desktop-computer.ts";
import { workspaceModeEnabled$ } from "./external/feature-switch.ts";
import {
  panelCollapsed$,
  panelParams,
  panelSession$,
} from "./chat-page/panel-location.ts";
import {
  panelRouteParams$,
  panelSearchParams$,
  updatePanelParams$,
  replacePanelParams$,
  updateSearchParams$,
} from "./route.ts";
import { command, computed, state } from "ccstate";
import { clearFileSelection } from "./projects/project-git-review.ts";
import { projects$ } from "./projects/projects.ts";
import { uuid } from "zod";
import { createResourceMonitor } from "./node-resources.ts";
import { createDesktopSignals } from "./remote-desktop.ts";
import { createAgentPanel } from "./remote-agent.ts";
import { createTerminalSignals } from "./remote-terminal.ts";

export const remotePanel$ = computed((get): RemotePanelTarget | null => {
  const params = get(panelSearchParams$);
  const type = params.get("pnl_type");
  const connectionId = uuid().safeParse(params.get("pnl_connectionId")).data;
  return connectionId && isNodeTab(type) ? { type, connectionId } : null;
});
export type NodeTab =
  "dashboard" | "terminal" | "desktop" | "agent" | "project";

export function isNodeTab(value: unknown): value is NodeTab {
  return (
    value === "dashboard" ||
    value === "terminal" ||
    value === "desktop" ||
    value === "agent" ||
    value === "project"
  );
}

interface RemotePanelTarget {
  readonly connectionId: string;
  readonly type: NodeTab;
}

const localProjects$ = computed((get) => {
  const connectionId = get(remotePanel$)?.connectionId;
  return get(projects$).filter((project) => {
    return (
      connectionId && project.connectionId === connectionId && project.path
    );
  });
});
const projectId$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_projectId");
});
const project$ = computed((get) => {
  const id = get(projectId$);
  return id
    ? get(localProjects$).find((item) => {
        return item.id === id;
      })
    : undefined;
});
const selectProject$ = command(({ get, set }, id: string | null) => {
  if (get(remotePanel$)?.type !== "project" || id === get(projectId$)) {
    return;
  }
  const params = new URLSearchParams(get(panelSearchParams$));
  clearFileSelection(params);
  if (id) {
    params.set("pnl_projectId", id);
  } else {
    params.delete("pnl_projectId");
  }
  set(replacePanelParams$, params);
});
const cwd$ = computed((get) => {
  return get(project$)?.path ?? undefined;
});

const switchDevice$ = command(({ get, set }, connectionId: string) => {
  const current = get(remotePanel$);
  if (
    !get(workspaceModeEnabled$) ||
    !current ||
    current.connectionId === connectionId
  ) {
    return;
  }
  // Preserve the panel context, but never carry a project, file or session across hosts.
  const params = get(panelRouteParams$);
  set(
    updatePanelParams$,
    panelParams({
      type: "dashboard",
      connectionId,
      threadId: params.get("pnl_threadId") ?? undefined,
      pinned: params.get("pnl_pinned") ?? undefined,
    }),
  );
});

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
  const dashboard = createResourceMonitor("sidebar");
  const desktop = createDesktopSignals();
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
    const target = get(remotePanel$);
    const mac = get(thisMac$);
    if (
      !target ||
      ((next === "terminal" || next === "desktop") &&
        !canOpenViewer(mac, next, target.connectionId))
    ) {
      return;
    }
    if (
      next === "desktop" ||
      (mac === undefined && target.type === "desktop")
    ) {
      set(desktopOpen$, true);
    }
    if (next !== "desktop" && get(desktop.phase$) === "controlling") {
      set(desktop.toggle$);
    }
    set(switchTab$, next);
    if (next === "terminal") {
      // On Mac a URL alone must not start a shell. Only a click can open
      // the first stream, owned by the same panel as subsequent tab changes.
      if (mac !== undefined && !get(terminal.opened$)) {
        const owner = get(panelSession$)?.signal;
        if (owner && !owner.aborted) {
          set(terminal.sync$, target.connectionId, owner);
        }
      }
      set(terminal.ensureSession$);
    }
  });
  return {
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
    switchDevice$,
    checkMacAccess$: command(({ get, set }) => {
      const target = get(remotePanel$);
      if (!target) {
        return;
      }
      const mac = get(thisMac$);
      // A restored capability must not reconnect a previously hidden viewer.
      if (!canOpenViewer(mac, "terminal", target.connectionId)) {
        set(terminal.close$);
      }
      if (!canOpenViewer(mac, "desktop", target.connectionId)) {
        set(desktopOpen$, false);
      }
    }),
    localProjects$,
    projectId$,
    project$,
    selectProject$,
    dashboard,
    terminal,
    desktop,
    select$,
    agent: createAgentPanel("sidebar", cwd$),
    tab$,
    agentOpen$: computed((get) => {
      return get(tab$) === "agent" && !get(panelCollapsed$);
    }),
    terminalOpen$: computed((get) => {
      // A folded deep link must not start a shell. Keep an existing session alive.
      return (
        get(terminal.opened$) ||
        (get(thisMac$) === undefined &&
          get(tab$) === "terminal" &&
          !get(panelCollapsed$))
      );
    }),
    desktopOpen$: computed((get) => {
      return (
        get(desktopOpen$) ||
        (get(thisMac$) === undefined && get(tab$) === "desktop")
      );
    }),
    disconnect$: command(({ set }) => {
      set(desktopOpen$, false);
      set(switchTab$, "dashboard");
    }),
  };
}

export const nodePanel = createNodePanel();

export const openDirectoryViewer$ = command(
  ({ get, set }, params: URLSearchParams) => {
    set(updateSearchParams$, params);
    const tab = get(nodePanel.tab$);
    if (tab === "terminal" || tab === "desktop") {
      set(nodePanel.select$, tab);
    }
  },
);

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
      get(nodePanel.terminalOpen$) &&
      !get(panelCollapsed$)
    ) {
      set(nodePanel.terminal.sync$, target.connectionId, signal);
    }
  },
);
