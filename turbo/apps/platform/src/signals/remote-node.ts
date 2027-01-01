import { canOpenViewer, thisMac$ } from "./desktop-computer.ts";

import { panelCollapsed$, panelParams } from "./chat-page/panel-location.ts";
import { isNodeTool, type NodeTool } from "./panel-routes.ts";
import {
  panelRouter,
  panelSearchParams$,
  updatePanelSearchParams$,
  updateSearchParams$,
  syncRoutePanel$,
} from "./route.ts";
import { command, computed, state } from "ccstate";
import { clearFileSelection } from "./projects/project-git-review.ts";
import { projects$ } from "./projects/projects.ts";
import { uuid } from "zod";
import { createResourceMonitor } from "./node-resources.ts";
import { createDesktopSignals } from "./remote-desktop.ts";
import { createAgentPanel } from "./remote-agent.ts";
import { createTerminalSignals } from "./remote-terminal.ts";

import { accessExpiry$ } from "./owned-computers.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "./remote-device-directory.ts";
import { deviceAccessAllowed } from "./remote-devices.ts";
import { now } from "../lib/time.ts";
import { detach, Reason } from "./utils.ts";
import { createSingleDevicePresence } from "./computer-presence.ts";
import { computers$ } from "./computer-signals.ts";

export interface RemotePanelTarget {
  readonly deviceId: string;
  readonly type: NodeTool;
}
export const remotePanel$ = computed((get): RemotePanelTarget | null => {
  const params = get(panelSearchParams$);
  if (params.get("pnl_type") !== "node") {
    return null;
  }
  const tool = params.get("pnl_tool");
  const deviceId = uuid().safeParse(params.get("pnl_deviceId")).data;
  if (!deviceId) {
    return null;
  }
  return {
    deviceId,
    type: isNodeTool(tool) ? tool : "dashboard",
  };
});

// Tool and session edits don't change the computer being resolved.
const deviceId$ = computed((get) => {
  return get(remotePanel$)?.deviceId;
});
const selectedDevice$ = computed(async (get) => {
  const deviceId = get(deviceId$);
  if (!deviceId) {
    return;
  }
  const { device, connection } = terminalDevice(
    await get(remoteDeviceDirectory$),
    deviceId,
  );
  if (!device) {
    return;
  }
  return { device, connection };
});

const onPanelPresenceChanged$ = command(
  ({ get, set }, id: string, _online: boolean | null) => {
    if (
      get(panelRouter.type$) === "node" &&
      get(panelRouter.session$) &&
      get(panelSearchParams$).get("pnl_deviceId") === id
    ) {
      set(syncRoutePanel$);
    }
  },
);

const panelPresence = createSingleDevicePresence(onPanelPresenceChanged$);

const presence$ = computed(async (get) => {
  const id = get(deviceId$);
  const liveOnline = get(panelPresence.online$);
  const selected = await get(selectedDevice$);
  if (!id || !selected || selected.device.sharedWithMe) {
    return null;
  }
  const connection = selected.connection;
  if (connection?.presence !== undefined) {
    if (connection.presence === null) {
      return false;
    }
    return liveOnline;
  }
  const computer = (await get(computers$)).get(id);
  return computer ? get(computer.online$) : null;
});

export const panelDevice$ = computed(async (get) => {
  // The directory authorizes the viewer. Presence is advisory and can be
  // unavailable independently, including on a shared computer.
  const [selected, presence] = await Promise.allSettled([
    get(selectedDevice$),
    get(presence$),
  ]);
  if (selected.status === "rejected") {
    throw selected.reason;
  }
  if (!selected.value) {
    return;
  }
  const offline = presence.status === "fulfilled" && presence.value === false;
  return { ...selected.value, offline };
});

interface PanelConnection {
  deviceId: string;
  resources: boolean;
  terminal: boolean;
  desktop: boolean;
  agent: boolean;
  preview: boolean;
  native: boolean;
}

const connection$ = computed(
  async (get): Promise<PanelConnection | undefined> => {
    get(accessExpiry$);
    const node = await get(panelDevice$);
    if (!node?.connection || node.offline) {
      return;
    }
    const { connection, device } = node;
    return {
      deviceId: device.id,
      resources: !!device.supportsResources,
      terminal: !!connection.supportsTerminal,
      desktop:
        !!connection.supportsRemoteDesktop &&
        (!!device.ownerAccess || deviceAccessAllowed(device, now(), "desktop")),
      agent: !!connection.supportsTerminal && !!connection.supportsAgent,
      preview:
        !!device.ownerAccess || deviceAccessAllowed(device, now(), "exec"),
      native: !!device.supportsTunnelV3 && !!device.serviceSessions,
    };
  },
);

const projectId$ = computed((get) => {
  return get(panelSearchParams$).get("pnl_projectId");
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
  set(updatePanelSearchParams$, params);
});
export const switchDevice$ = command(({ get, set }, deviceId: string) => {
  if (!get(remotePanel$)) {
    return;
  }
  const params = get(panelSearchParams$);
  set(
    updatePanelSearchParams$,
    panelParams({
      type: "node",
      deviceId,
      threadId: params.get("pnl_threadId") ?? undefined,
    }),
  );
});

const tool$ = computed((get) => {
  return get(remotePanel$)?.type;
});
function createProjectSignals(deviceId: string) {
  const localProjects$ = computed((get) => {
    return get(projects$).filter((project) => {
      return project.deviceId === deviceId && project.path;
    });
  });
  const project$ = computed((get) => {
    const id = get(projectId$);
    return id
      ? get(localProjects$).find((item) => {
          return item.id === id;
        })
      : undefined;
  });
  const cwd$ = computed((get) => {
    return get(project$)?.path ?? undefined;
  });

  const gitFolder$ = computed((get) => {
    const path = get(tool$) === "project" && get(cwd$);
    return path ? { deviceId, path } : null;
  });

  const switchTool$ = command(
    ({ get, set }, next: NodeTool, selection?: string) => {
      const target = get(remotePanel$);
      if (!target) {
        return;
      }
      const current = get(panelSearchParams$);
      const params = panelParams({
        type: "node",
        deviceId: target.deviceId,
        threadId: current.get("pnl_threadId") ?? undefined,
        tool: next === "dashboard" ? undefined : next,
        sessionId: next === "terminal" ? selection : undefined,
        agentSession: next === "agent" ? selection : undefined,
        projectId:
          next === "project"
            ? selection
            : next === "terminal" && !selection
              ? get(project$)?.id
              : undefined,
      });
      set(updatePanelSearchParams$, params);
    },
  );

  return { localProjects$, project$, cwd$, gitFolder$, switchTool$ };
}

function createViewers(id: string) {
  const { localProjects$, project$, cwd$, gitFolder$, switchTool$ } =
    createProjectSignals(id);
  const dashboard = createResourceMonitor();
  const desktop = createDesktopSignals(
    computed((get) => {
      return get(tool$) === "desktop" && !get(panelCollapsed$);
    }),
  );
  const agent = createAgentPanel("sidebar", cwd$, id);
  const terminal = createTerminalSignals({
    cwd$,
    active$: computed((get) => {
      return get(tool$) === "terminal" && !get(panelCollapsed$);
    }),
    empty$: command(({ get, set }) => {
      if (get(tool$) === "terminal") {
        set(switchTool$, "dashboard");
      }
    }),
  });

  return {
    localProjects$,
    project$,
    gitFolder$,
    switchTool$,
    dashboard,
    desktop,
    terminal,
    agent,
  };
}
type Viewers = ReturnType<typeof createViewers>;

type ViewerSession = ReturnType<typeof createNodeSession>;

function createViewerCommands(
  id: string,
  viewers: Viewers,
  session: ViewerSession,
) {
  const { switchTool$, desktop, terminal, agent } = viewers;
  const allowed$ = computed((get) => {
    const mac = get(thisMac$);
    const access = get(session.target$);
    const native = mac === undefined || access?.native;
    return {
      terminal:
        native && access?.terminal && canOpenViewer(mac, "terminal", id),
      desktop: native && access?.desktop && canOpenViewer(mac, "desktop", id),
    };
  });
  const resumeTerminal$ = computed((get) => {
    if (get(tool$) === "terminal") {
      return (
        get(thisMac$) === undefined ||
        get(terminal.opened$) ||
        !!get(terminal.sessionId$)
      );
    }
    return (
      get(tool$) === "dashboard" &&
      get(thisMac$) === undefined &&
      get(session.target$)?.preview
    );
  });
  const enforceAccess$ = command(({ get, set }) => {
    const allowed = get(allowed$);
    if (!allowed.terminal) {
      set(terminal.close$);
    }
    if (!allowed.desktop) {
      set(desktop.close$);
    }
    return allowed;
  });
  const sync$ = command(({ get, set }, selectionChanged: boolean) => {
    const current = set(session.read$, id);
    if (!current) {
      return;
    }
    const { connection, signal } = current;
    const tool = get(tool$);
    const collapsed = get(panelCollapsed$);
    const allowed = set(enforceAccess$);
    if (
      (tool !== "desktop" || collapsed) &&
      get(desktop.phase$) === "controlling"
    ) {
      set(desktop.toggle$);
    }
    const preview = tool === "dashboard" && connection.preview;
    if (collapsed || !connection.agent) {
      set(agent.close$);
    } else if (tool === "agent" || preview) {
      set(agent.sync$, id, selectionChanged, signal, preview);
    } else if (get(agent.view$).phase !== "empty") {
      // A list-only stream still supplies the session menu in other tools.
      set(agent.close$);
    }
    if (!collapsed && allowed.terminal && get(resumeTerminal$)) {
      set(terminal.sync$, id, signal, preview, selectionChanged);
    }
    if (
      !collapsed &&
      tool === "desktop" &&
      allowed.desktop &&
      !get(desktop.opened$) &&
      get(session.resumeDesktop$) === id
    ) {
      set(session.clearResumeDesktop$);
      // Returning from offline restores view-only watching, never control.
      set(desktop.open$, id, signal, true);
    }
  });
  const select$ = command(
    ({ get, set }, next: NodeTool, selection?: string) => {
      const current = set(session.read$, id);
      if (
        !current ||
        ((next === "terminal" || next === "desktop") && !get(allowed$)[next])
      ) {
        return;
      }
      if (
        next === "agent" &&
        selection &&
        get(tool$) === "agent" &&
        get(panelSearchParams$).get("pnl_agentSession") === selection
      ) {
        if (get(agent.view$).phase === "unavailable") {
          set(agent.action$, { type: "attach", name: selection });
        }
        return;
      }
      if (
        next !== get(tool$) ||
        selection ||
        (next !== "desktop" && next !== "terminal")
      ) {
        set(switchTool$, next, selection);
      }

      if (
        next === "terminal" &&
        !get(terminal.opened$) &&
        !get(panelCollapsed$)
      ) {
        set(terminal.sync$, id, current.signal, false);
      } else if (next === "desktop" && !get(desktop.opened$)) {
        set(desktop.open$, id, current.signal);
      }
    },
  );
  return { sync$, select$, allowed$, enforceAccess$ };
}

function createNodePanelSignals(id: string, session: ViewerSession) {
  const viewers = createViewers(id);
  const {
    localProjects$,
    project$,
    gitFolder$,
    switchTool$,
    dashboard,
    desktop,
    terminal,
    agent,
  } = viewers;
  const { sync$, select$, allowed$, enforceAccess$ } = createViewerCommands(
    id,
    viewers,
    session,
  );
  const expandedUsage$ = state(false);
  return Object.freeze({
    expandedUsage$: computed((get) => {
      return get(expandedUsage$);
    }),
    toggleUsage$: command(({ get, set }) => {
      set(expandedUsage$, !get(expandedUsage$));
    }),
    loading$: computed((get) => {
      const connection = get(session.target$);
      if (!connection || get(tool$) !== "dashboard" || get(desktop.opened$)) {
        return false;
      }
      const shell = get(terminal.terminalView$);
      return (
        (connection.resources && get(dashboard.sample$) === undefined) ||
        (connection.preview &&
          ((connection.terminal &&
            get(thisMac$) === undefined &&
            shell.phase === "connecting") ||
            (connection.agent && get(agent.view$).phase === "connecting")))
      );
    }),
    popOutAgent$: command(({ get, set }) => {
      const params = get(panelSearchParams$);
      const name = params.get("pnl_agentSession");
      const mac = get(thisMac$);
      const computer = window.okouDesktop?.computer;
      if (
        get(tool$) !== "agent" ||
        !set(session.read$, id)?.connection.agent ||
        !name ||
        !mac?.computersAvailable ||
        !mac.supportsAgentViewer ||
        !computer
      ) {
        return false;
      }
      computer.open("agent", id, name);
      return true;
    }),
    sync$,
    select$,
    allowed$,
    dashboard,
    terminal,
    desktop,
    agent,
    localProjects$,
    gitFolder$,
    projectId$,
    project$,
    selectProject$,
    checkMacAccess$: command(({ get, set }, initial: boolean) => {
      if (initial && get(tool$) === "terminal") {
        // Only the first bridge snapshot completes an interrupted setup.
        set(sync$, false);
      } else {
        set(enforceAccess$);
      }
    }),
    newTerminal$: command(({ get, set }) => {
      const current = set(session.read$, id);
      if (!current || !get(allowed$).terminal) {
        return;
      }
      set(switchTool$, "terminal");
      set(terminal.create$, id, current.signal);
    }),
    disconnect$: command(({ set }) => {
      set(session.clearResumeDesktop$);
      set(desktop.close$);
      set(switchTool$, "dashboard");
    }),
  });
}

// A router session owns one live connection. Tool, project and shell edits
// keep its viewers. Replacing the session drops the entire graph.
function createNodeSession() {
  // Only commit a resolved directory result. While access refreshes, keep
  // the current panel mounted until its identity or permissions change.
  const target$ = state<PanelConnection | undefined>(undefined);
  const resumeDesktop$ = state<string | undefined>(undefined);
  return {
    target$: computed((get) => {
      return get(target$);
    }),
    deviceId$: computed((get) => {
      return get(target$)?.deviceId;
    }),
    resumeDesktop$: computed((get) => {
      return get(resumeDesktop$);
    }),
    clearResumeDesktop$: command(({ set }) => {
      set(resumeDesktop$, undefined);
    }),
    read$: command(({ get, set }, id: string) => {
      const connection = get(target$);
      const signal = set(panelRouter.readSignal$);
      return connection?.deviceId === id && signal && !signal.aborted
        ? { connection, signal }
        : undefined;
    }),
    bind$: command(
      (
        { get, set },
        connection: PanelConnection | undefined,
        owner: AbortSignal,
      ) => {
        const previous = get(target$);
        const changed = previous?.deviceId !== connection?.deviceId;
        const old = changed && get(nodePanel$);
        if (old) {
          if (
            !connection &&
            previous &&
            get(tool$) === "desktop" &&
            get(old.desktop.opened$)
          ) {
            set(resumeDesktop$, previous.deviceId);
          } else if (connection && connection.deviceId !== previous?.deviceId) {
            set(resumeDesktop$, undefined);
          }
          set(old.terminal.close$);
          set(old.agent.close$);
          set(old.desktop.close$);
          set(old.dashboard.watch$, undefined, owner);
        }
        set(target$, connection);
        return changed;
      },
    ),
  };
}
const nodeSession$ = computed((get) => {
  if (get(panelRouter.type$) !== "node" || !get(panelRouter.session$)) {
    return null;
  }
  return createNodeSession();
});
export const nodePanel$ = computed((get) => {
  const session = get(nodeSession$);
  if (!session) {
    return null;
  }
  const id = get(session.deviceId$);
  return id ? createNodePanelSignals(id, session) : null;
});

export const selectedGitFolder$ = computed((get) => {
  const panel = get(nodePanel$);
  return panel && get(panel.gitFolder$);
});

// Directory updates can revoke individual services without changing the computer.
export const syncNodePanel$ = command(
  async ({ get, set }, selectionChanged: boolean, parent: AbortSignal) => {
    const session = get(nodeSession$);
    if (!session) {
      return;
    }
    set(panelPresence.watch$, get(deviceId$), parent);
    const snapshot = get(connection$);
    const node = await snapshot;
    parent.throwIfAborted();
    if (snapshot !== get(connection$)) {
      return;
    }
    const previous = get(session.target$);
    const changed = set(session.bind$, node, parent);
    if (changed && get(tool$) === "project") {
      set(syncRoutePanel$);
    }
    const panel = get(nodePanel$);
    if (node && panel) {
      if (changed || previous?.resources !== node.resources) {
        set(
          panel.dashboard.watch$,
          node.resources ? node.deviceId : undefined,
          parent,
        );
      }
      if (!changed && previous?.preview && !node.preview) {
        set(panel.terminal.close$);
        set(panel.agent.close$);
      }
      set(panel.sync$, changed || selectionChanged);
    }
  },
);
export const setupNodePanel$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    document.addEventListener(
      "visibilitychange",
      () => {
        const node = get(nodeSession$);
        const panel = get(nodePanel$);
        const connection = node && get(node.target$);
        if (panel && connection?.resources) {
          set(panel.dashboard.watch$, connection.deviceId, signal);
        }
      },
      { signal },
    );
    await set(syncNodePanel$, true, signal);
  },
);

export const checkMacAccess$ = command(({ get, set }, initial: boolean) => {
  const panel = get(nodePanel$);
  if (panel) {
    set(panel.checkMacAccess$, initial);
  }
});

// A directory click can navigate and request a viewer in the same turn.
const openSelectedViewer$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const tab = get(tool$);
    if (tab !== "terminal" && tab !== "desktop") {
      return;
    }
    const snapshot = get(connection$);
    await snapshot;
    signal.throwIfAborted();
    const panel = get(nodePanel$);
    if (panel && tab === get(tool$) && snapshot === get(connection$)) {
      set(panel.select$, tab);
    }
  },
);
export const requestSelectedViewer$ = command(({ set }) => {
  const signal = set(panelRouter.readSignal$);
  if (signal) {
    detach(set(openSelectedViewer$, signal), Reason.DomCallback);
  }
});
export const openDirectoryViewer$ = command(
  ({ set }, params: URLSearchParams) => {
    set(updateSearchParams$, params);
    set(requestSelectedViewer$);
  },
);
