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

import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "./remote-device-directory.ts";
import { deviceAccessAllowed } from "./remote-devices.ts";
import { now } from "../lib/time.ts";
import { onRef } from "./utils.ts";

export interface RemotePanelTarget {
  readonly deviceId?: string;
  readonly connectionId?: string;
  readonly type: NodeTool;
}
export const remotePanel$ = computed((get): RemotePanelTarget | null => {
  const params = get(panelSearchParams$);
  if (params.get("pnl_type") !== "node") {
    return null;
  }
  const tool = params.get("pnl_tool");
  const deviceId = uuid().safeParse(params.get("pnl_deviceId")).data;
  const connectionId = uuid().safeParse(params.get("pnl_connectionId")).data;
  if (
    (!connectionId && !deviceId) ||
    (params.has("pnl_connectionId") && !connectionId) ||
    (params.has("pnl_deviceId") && !deviceId)
  ) {
    return null;
  }
  return {
    deviceId,
    connectionId,
    type: isNodeTool(tool) ? tool : "dashboard",
  };
});

export const panelDevice$ = computed(async (get) => {
  const target = get(remotePanel$);
  if (!target) {
    return;
  }
  const devices = await get(remoteDeviceDirectory$);
  const device = target.deviceId
    ? devices.find((d) => {
        return d.id === target.deviceId;
      })
    : target.connectionId
      ? terminalDevice(devices, target.connectionId).device
      : undefined;
  if (!device) {
    return;
  }
  const connection = target.connectionId
    ? device.connections.find((c) => {
        return c.id === target.connectionId;
      })
    : device.connections.length === 1
      ? device.connections[0]
      : undefined;
  if (target.connectionId && !connection) {
    return;
  }
  return { device, connection };
});

const owner$ = state<{
  id: string;
  deviceId: string;
  signal: AbortSignal;
  terminal: boolean;
  agent: boolean;
  resources: boolean;
  preview: boolean;
} | null>(null);
// A project may only read folders on the connection resolved by the device directory.
const localProjects$ = computed((get) => {
  const owner = get(owner$);
  const target = get(remotePanel$);
  if (
    !owner ||
    !target ||
    (target.deviceId && target.deviceId !== owner.deviceId) ||
    (target.connectionId && target.connectionId !== owner.id)
  ) {
    return [];
  }
  const connectionId = owner.id;
  return get(projects$).filter((project) => {
    return project.connectionId === connectionId && project.path;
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
  set(updatePanelSearchParams$, params);
});
const cwd$ = computed((get) => {
  return get(project$)?.path ?? undefined;
});

const switchDevice$ = command(
  ({ get, set }, deviceId: string, connectionId?: string) => {
    if (!get(remotePanel$)) {
      return;
    }
    const params = get(panelSearchParams$);
    set(
      updatePanelSearchParams$,
      panelParams({
        type: "node",
        deviceId,
        connectionId,
        threadId: params.get("pnl_threadId") ?? undefined,
      }),
    );
  },
);

const tool$ = computed((get) => {
  return get(remotePanel$)?.type;
});
const desktopOpen$ = state(false);
const terminalIntent$ = state(false);
const dashboard = createResourceMonitor("sidebar");
const desktop = createDesktopSignals();
const agent = createAgentPanel("sidebar", cwd$);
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
      connectionId: target.connectionId,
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
const first$ = state(true);
const expandedUsage$ = state(false);
const needsTerminal$ = computed((get) => {
  const tool = get(tool$);
  if (tool === "terminal") {
    return get(thisMac$) === undefined || get(terminalIntent$);
  }
  return (
    tool === "dashboard" && get(thisMac$) === undefined && get(owner$)?.preview
  );
});
const sync$ = command(({ get, set }, selectionChanged: boolean) => {
  const owner = get(owner$);
  if (!owner || owner.signal.aborted) {
    return;
  }
  const { id, signal } = owner;
  const tool = get(tool$);
  if (tool !== "dashboard") {
    set(first$, false);
  }
  const collapsed = get(panelCollapsed$);
  const mac = get(thisMac$);
  if (
    (tool !== "desktop" || collapsed) &&
    get(desktop.phase$) === "controlling"
  ) {
    set(desktop.toggle$);
  }
  if (tool !== "terminal" || collapsed) {
    set(terminal.stopInput$);
  }
  if (collapsed) {
    set(agent.close$);
    return;
  }

  const preview = tool === "dashboard" && owner.preview;
  if (owner.agent && (tool === "agent" || preview)) {
    set(agent.sync$, id, selectionChanged, signal, tool === "dashboard");
  } else if (get(agent.view$).phase !== "empty") {
    set(agent.close$);
  }
  if (
    owner.terminal &&
    canOpenViewer(mac, "terminal", id) &&
    get(needsTerminal$)
  ) {
    set(terminal.sync$, id, signal, tool === "dashboard");
  }
});
const select$ = command(({ get, set }, next: NodeTool, selection?: string) => {
  const id = get(owner$)?.id ?? get(remotePanel$)?.connectionId;
  if (
    !id ||
    ((next === "terminal" || next === "desktop") &&
      !canOpenViewer(get(thisMac$), next, id))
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
  if (next === "desktop") {
    set(desktopOpen$, true);
  }
  if (next === "terminal") {
    set(terminalIntent$, true);
  }
  if (
    next === get(tool$) &&
    !selection &&
    (next === "desktop" || next === "terminal")
  ) {
    set(sync$, false);
    return;
  }
  set(switchTool$, next, selection);
});
const mount$ = onRef(
  command(async ({ get, set }, _el: HTMLDivElement, signal: AbortSignal) => {
    const owner = set(panelRouter.readSignal$);
    if (!owner || owner.aborted) {
      return;
    }
    const scope = AbortSignal.any([signal, owner]);
    const node = await get(panelDevice$);
    signal.throwIfAborted();
    owner.throwIfAborted();
    if (!node?.connection) {
      return;
    }
    const { connection, device } = node;
    set(owner$, {
      id: connection.id,
      deviceId: device.id,
      signal: scope,
      resources: !!device.supportsResources,
      terminal: !!connection.supportsTerminal,
      agent: !!connection.supportsTerminal && !!connection.supportsAgent,
      preview:
        !!device.ownerAccess || deviceAccessAllowed(device, now(), "exec"),
    });
    scope.addEventListener(
      "abort",
      () => {
        set(owner$, null);
        set(first$, true);
        set(expandedUsage$, false);
        set(desktopOpen$, false);
        set(terminalIntent$, false);
        set(desktop.resetPreference$);
        set(terminal.clearIntent$);
      },
      { once: true },
    );
    document.addEventListener(
      "visibilitychange",
      () => {
        if (document.hidden) {
          set(terminal.stopInput$);
        }
      },
      { signal: scope },
    );
    if (get(tool$) === "project") {
      set(syncRoutePanel$);
    }
    set(sync$, true);
    await set(dashboard.start$, connection.id, scope);
  }),
);
export const nodePanel = Object.freeze({
  dashboardShown$: command(({ set }, el: HTMLDivElement | null) => {
    if (el) {
      set(first$, false);
    }
  }),
  expandedUsage$: computed((get) => {
    return get(expandedUsage$);
  }),
  toggleUsage$: command(({ get, set }) => {
    set(expandedUsage$, !get(expandedUsage$));
  }),
  loading$: computed((get) => {
    const owner = get(owner$);
    if (!get(first$)) {
      return false;
    }
    if (!owner) {
      return true;
    }
    const shell = get(terminal.terminalView$);
    return (
      (owner.resources && get(dashboard.sample$) === undefined) ||
      (owner.preview &&
        ((owner.terminal &&
          get(thisMac$) === undefined &&
          shell.phase === "connecting") ||
          (owner.agent && get(agent.view$).phase === "connecting")))
    );
  }),
  popOutAgent$: command(({ get }) => {
    const owner = get(owner$);
    const params = get(panelSearchParams$);
    const name = params.get("pnl_agentSession");
    const mac = get(thisMac$);
    const computer = window.okouDesktop?.computer;
    if (
      get(tool$) !== "agent" ||
      !owner?.agent ||
      owner.signal.aborted ||
      params.has("pnl_agentRef") ||
      !name ||
      !mac?.computersAvailable ||
      !mac.supportsAgentViewer ||
      !computer
    ) {
      return false;
    }
    computer.open("agent", owner.id, name);
    return true;
  }),
  switchDevice$,
  mount$,
  sync$,
  select$,
  tool$,
  dashboard,
  terminal,
  desktop,
  agent,
  localProjects$,
  projectId$,
  project$,
  selectProject$,
  checkMacAccess$: command(({ get, set }) => {
    const id = get(owner$)?.id;
    if (!id) {
      return;
    }
    const mac = get(thisMac$);
    if (!canOpenViewer(mac, "terminal", id)) {
      set(terminal.close$);
      set(terminalIntent$, false);
    }
    if (!canOpenViewer(mac, "desktop", id)) {
      set(desktopOpen$, false);
    }
  }),
  newTerminal$: command(({ get, set }) => {
    const owner = get(owner$);
    if (
      !owner?.terminal ||
      !canOpenViewer(get(thisMac$), "terminal", owner.id)
    ) {
      return;
    }
    set(terminalIntent$, true);
    set(switchTool$, "terminal");
    set(terminal.create$, owner.id, owner.signal);
  }),
  terminalOpen$: computed((get) => {
    return get(terminalIntent$) || get(terminal.opened$);
  }),
  desktopOpen$: computed((get) => {
    return get(desktopOpen$);
  }),
  disconnect$: command(({ set }) => {
    set(desktopOpen$, false);
    set(switchTool$, "dashboard");
  }),
});
export const openDirectoryViewer$ = command(
  ({ get, set }, params: URLSearchParams) => {
    set(updateSearchParams$, params);
    const tab = get(nodePanel.tool$);
    if (tab === "terminal" || tab === "desktop") {
      set(nodePanel.select$, tab);
    }
  },
);
