import { useNodePanel } from "./use-node-panel.ts";
import { Button, cn, PanelBody, PanelHeader } from "@okouai/ui";
import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { popOutMacAgent$ } from "../../signals/chat-page/panel-coordinator.ts";
import { useClosePanel } from "./use-panel-actions.ts";
import type { NodeTool } from "../../signals/panel-routes.ts";
import { panelRouteParams$ } from "../../signals/route.ts";
import {
  nodePanel$,
  panelDevice$,
  type RemotePanelTarget,
} from "../../signals/remote-node.ts";
import { desktopHref } from "../../signals/remote-desktop.ts";
import {
  thisMac$,
  canOpenViewer,
  openMacViewer$,
} from "../../signals/desktop-computer.ts";
import { ProjectWorkspace } from "../projects/project-git.tsx";
import { ConnectDeviceButton } from "./device-setup-dialog.tsx";
import {
  DashboardSkeleton,
  SessionSurface,
  SystemUsage,
} from "./device-dashboard.tsx";
import { MacViewerPrompt } from "./mac-viewer-prompt.tsx";
import { deviceOfflineImg } from "./platform-assets.ts";
import { AgentList, AgentPanel } from "./remote-agent.tsx";
import { RemoteDesktop, RemotePanelActions } from "./remote-desktop.tsx";
import { RemoteTerminal } from "./remote-terminal.tsx";
import { RemoteViewport } from "./remote-viewport.tsx";
import { WorkspaceDeviceControls } from "./workspace-device-controls.tsx";

function usePopout(tab: NodeTool, deviceId: string) {
  const nodePanel = useNodePanel();
  // The destination must follow the selection, even before the host attaches.
  const params = useGet(panelRouteParams$);
  const session = useGet(nodePanel.terminal.sessionId$);
  const mac = useGet(thisMac$);
  const open = useSet(openMacViewer$);
  const openAgent = useClosePanel(popOutMacAgent$);
  if (mac !== undefined && (tab === "terminal" || tab === "desktop")) {
    if (
      !canOpenViewer(mac, tab, deviceId) ||
      (tab === "terminal" && session && !mac?.supportsTerminalSession)
    ) {
      return undefined;
    }
    return () => {
      open(tab, deviceId, tab === "terminal" ? session : undefined);
    };
  }
  if (tab === "agent") {
    const name = params.get("pnl_agentSession");
    if (name && mac?.supportsAgentViewer) {
      if (!mac.computersAvailable) {
        return undefined;
      }
      return openAgent;
    }
    const destination = new URLSearchParams({
      scope: "remote-control",
      localAgent: deviceId,
    });
    if (name) {
      destination.set("session", name);
    }
    return "/connectors?" + destination.toString();
  }
  return tab === "desktop"
    ? desktopHref(deviceId)
    : tab === "terminal"
      ? "/connectors?scope=remote-control&terminal=" +
        encodeURIComponent(deviceId) +
        (session ? "&session=" + encodeURIComponent(session) : "")
      : undefined;
}
interface NodeProps {
  readonly device: RemoteDirectoryDevice;
  readonly connection: RemoteDeviceConnection;
  readonly requested: NodeTool;
  readonly onClose: () => void;
}

function EmptyTerminal() {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  const shell = useGet(nodePanel.terminal.terminalView$);
  const create = useSet(nodePanel.newTerminal$);
  if (shell.phase !== "ready" || shell.id || shell.ids.length) {
    return null;
  }
  return (
    <div className="flex flex-1 items-end justify-center">
      <Button onClick={create}>
        {t(($) => {
          return $.webTerminal.create;
        })}
      </Button>
    </div>
  );
}
interface SessionProps extends Pick<NodeProps, "device" | "onClose"> {
  readonly id: string;
  readonly tool: NodeTool;
  readonly terminal?: boolean;
  readonly desktop?: boolean;
}
function SessionViews({
  tool,
  id,
  device,
  onClose,
  terminal,
  desktop,
}: SessionProps) {
  const nodePanel = useNodePanel();
  const disconnect = useSet(nodePanel.disconnect$);
  const terminalOpen = useGet(nodePanel.terminal.opened$);
  const desktopOpen = useGet(nodePanel.desktop.opened$);
  const home = tool === "dashboard";
  const phase = useGet(nodePanel.desktop.phase$);
  const shell = useGet(nodePanel.terminal.terminalView$);
  const previewDesktop =
    desktopOpen && (phase === "watching" || phase === "controlling");
  return (
    <div
      hidden={
        home ? !terminal && !desktop : tool !== "terminal" && tool !== "desktop"
      }
      className={cn(
        "min-h-0",
        home
          ? cn("grid shrink-0 gap-3", terminal && desktop && "@lg:grid-cols-2")
          : "flex flex-1",
      )}
    >
      {terminal && (
        <SessionSurface
          kind="terminal"
          visible={home || tool === "terminal"}
          preview={home}
          live={!!shell.id}
        >
          {tool === "terminal" && <EmptyTerminal />}
          {terminalOpen && (
            <RemoteTerminal
              embedded
              preview={home}
              signals={nodePanel.terminal}
              deviceId={id}
              onClose={onClose}
            />
          )}
        </SessionSurface>
      )}
      {desktop && (
        <SessionSurface
          kind="desktop"
          visible={home || tool === "desktop"}
          preview={home}
          live={previewDesktop}
        >
          {desktopOpen && (
            <RemoteDesktop
              embedded
              preview={home}
              signals={nodePanel.desktop}
              deviceId={id}
              name={device.displayName}
              onClose={disconnect}
            />
          )}
        </SessionSurface>
      )}
    </div>
  );
}
function useConfirmViewer(
  requested: NodeTool,
  terminal?: boolean,
  desktop?: boolean,
) {
  const nodePanel = useNodePanel();
  const mac = useGet(thisMac$);
  const terminalOpen = useGet(nodePanel.terminal.opened$);
  const desktopOpen = useGet(nodePanel.desktop.opened$);
  if (
    requested === "terminal" &&
    mac !== undefined &&
    (!terminalOpen || !terminal)
  ) {
    return requested;
  }
  if (requested === "desktop" && (desktop ? !desktopOpen : mac !== undefined)) {
    return requested;
  }
  return undefined;
}

function ConnectedNode({ device, connection, requested, onClose }: NodeProps) {
  const nodePanel = useNodePanel();
  const id = connection.id;
  const { terminal, desktop } = useGet(nodePanel.allowed$);
  const agent = !!connection.supportsAgent && !!connection.supportsTerminal;
  const supported = {
    terminal,
    desktop,
    agent,
    dashboard: true,
    project: true,
  };
  const tool = supported[requested] ? requested : "dashboard";
  const popout = usePopout(tool, id);
  const select = useSet(nodePanel.select$);

  const loading = useGet(nodePanel.loading$);
  const home = tool === "dashboard";
  const confirm = useConfirmViewer(requested, terminal, desktop);
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      {home && loading && !confirm ? (
        <DashboardSkeleton />
      ) : (
        <>
          <WorkspaceDeviceControls
            device={device}
            connection={connection}
            tool={tool}
            terminal={terminal}
            desktop={desktop}
            agent={agent}
            popout={popout}
            onDashboard={() => {
              return select("dashboard");
            }}
            onClose={onClose}
          />
          {confirm ? (
            <MacViewerPrompt
              action={confirm}
              deviceId={id}
              onConfirm={() => {
                return select(requested);
              }}
              onClose={onClose}
            />
          ) : (
            <PanelBody
              contentClassName={cn(
                "flex flex-col",
                home ? "gap-5 px-4 pb-5" : "h-full overflow-hidden",
              )}
            >
              {home && (
                <div className="shrink-0">
                  <SystemUsage
                    name={device.displayName}
                    supported={!!device.supportsResources}
                  />
                </div>
              )}
              <SessionViews
                tool={tool}
                terminal={terminal}
                desktop={desktop}
                onClose={onClose}
                id={id}
                device={device}
              />
              {home && agent && <AgentList />}
              {tool === "agent" && (
                <AgentPanel panel={nodePanel.agent} deviceId={id} />
              )}
              {tool === "project" && <ProjectWorkspace />}
            </PanelBody>
          )}
        </>
      )}
    </div>
  );
}

export function RemoteNodeSidebar({
  target,
  onClose,
}: {
  readonly target: RemotePanelTarget;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const result = useLastLoadable(panelDevice$);
  const panel = useGet(nodePanel$);
  const data = result.state === "hasData" ? result.data : undefined;
  const device = data?.device;
  const connection = data?.connection;
  const title =
    device?.displayName ??
    t(($) => {
      return $.remoteDevices.title;
    });
  return (
    <RemoteViewport sidebar label={title}>
      {result.state === "loading" || (connection && !data.offline && !panel) ? (
        <DashboardSkeleton />
      ) : !device ? (
        <>
          <PanelHeader>
            <span className="flex-1">{title}</span>
            <RemotePanelActions sidebar onClose={onClose} />
          </PanelHeader>
          <p role="status" className="p-4 text-sm text-muted-foreground">
            {t(($) => {
              return $.appShell.sidebar.workspace.unavailable;
            })}
          </p>
        </>
      ) : connection && !data.offline ? (
        <ConnectedNode
          key={connection.id}
          device={device}
          connection={connection}
          requested={target.type}
          onClose={onClose}
        />
      ) : (
        <>
          <WorkspaceDeviceControls
            tool="dashboard"
            device={device}
            onClose={onClose}
          />
          <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-3 p-5 text-center text-sm text-muted-foreground">
            {connection ? (
              <>
                <img
                  src={deviceOfflineImg}
                  alt=""
                  role="presentation"
                  className="h-24 w-36 object-contain"
                />
                <p className="font-medium text-foreground">
                  {t(($) => {
                    return $.remoteDevices.offline;
                  })}
                </p>
                <p className="max-w-md text-balance">
                  {t(($) => {
                    return $.computers.reconnect;
                  })}
                </p>
              </>
            ) : (
              <>
                <p>
                  {t(($) => {
                    return $.remoteDevices.noConnectionsHelp;
                  })}
                </p>
                {!device.sharedWithMe && (
                  <ConnectDeviceButton variant="neutral" />
                )}
              </>
            )}
          </div>
        </>
      )}
    </RemoteViewport>
  );
}
