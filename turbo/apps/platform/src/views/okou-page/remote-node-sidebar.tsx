import { workspaceModeEnabled$ } from "../../signals/external/feature-switch.ts";
import { RemoteDeviceSwitcher } from "./remote-device-switcher.tsx";
import { WorkspaceDeviceControls } from "./workspace-device-controls.tsx";
import { isNodeTab, type NodeTab } from "../../signals/panel-routes.ts";
import { panelRouteParams$ } from "../../signals/route.ts";
import type { ReactNode } from "react";
import { RemoteViewport } from "./remote-viewport.tsx";
import {
  thisMac$,
  canOpenViewer,
  openMacAgent$,
  openMacViewer$,
} from "../../signals/desktop-computer.ts";
import { MacViewerPrompt } from "./mac-viewer-prompt.tsx";
import { ProjectTab, ProjectWorkspace } from "../projects/project-git.tsx";
import { AgentTab, AgentPanel } from "./remote-agent.tsx";
import { getNodeCapabilities } from "./remote-node-actions.tsx";
import {
  Button,
  PanelBody,
  PanelHeader,
  DropdownMenuLabel,
  DropdownMenuGroup,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  Skeleton,
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
  TooltipHint,
} from "@okouai/ui";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
  Bot,
  Check,
  ChevronDown,
  Ellipsis,
  ExternalLink,
  FolderOpen,
  Laptop,
  type LucideIcon,
  Minimize,
  Monitor,
  Plus,
  Smartphone,
  SquareTerminal,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { now } from "../../lib/time.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { sidebarViewport } from "../../signals/remote-viewport.ts";
import { desktopHref } from "../../signals/remote-desktop.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "../../signals/remote-device-directory.ts";
import { nodePanel, remotePanel$ } from "../../signals/remote-node.ts";
import { ResourceDetails } from "./node-resources.tsx";
import {
  DesktopMenu,
  RemoteDesktop,
  RemotePanelActions,
} from "./remote-desktop.tsx";
import { SidebarDesktopControls } from "./remote-session-bar.tsx";
import { RemoteTerminal } from "./remote-terminal.tsx";

function TerminalTab({ menuOnly = false }: { readonly menuOnly?: boolean }) {
  const { t } = useTranslation();
  const { ids, id, titles, phase } = useGet(nodePanel.terminal.terminalView$);
  const send = useSet(nodePanel.terminal.terminalAction$);
  const title = (key: string, index: number) => {
    return (
      titles?.[key]?.trim() ||
      t(
        ($) => {
          return $.webTerminal.numbered;
        },
        { number: index + 1 },
      )
    );
  };
  const first = ids[0];
  const current = id && ids.includes(id) ? id : first;
  const label = current
    ? title(current, ids.indexOf(current))
    : t(($) => {
        return $.webTerminal.title;
      });
  const disabled = phase !== "ready" && phase !== "unavailable";
  const items = (
    <>
      {ids.map((key, i) => {
        return (
          <DropdownMenuItem
            key={key}
            onClick={() => {
              send({ type: "attach", id: key });
            }}
          >
            <SquareTerminal />
            <span className="truncate" dir="auto">
              {title(key, i)}
            </span>
            {key === id && <Check className="ml-auto" />}
          </DropdownMenuItem>
        );
      })}
      {ids.length > 0 && <DropdownMenuSeparator />}
      <DropdownMenuItem
        onClick={() => {
          send({ type: "create" });
        }}
      >
        <Plus />
        {t(($) => {
          return $.webTerminal.create;
        })}
      </DropdownMenuItem>
      {id && (
        <DropdownMenuItem
          onClick={() => {
            send({ type: "end", id });
          }}
        >
          <X />
          {t(($) => {
            return $.webTerminal.end;
          })}
        </DropdownMenuItem>
      )}
    </>
  );
  if (menuOnly) {
    return disabled ? null : items;
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        disabled={disabled}
        render={
          <TabsTrigger value="terminal" className="min-w-0 max-w-64 shrink">
            <SquareTerminal aria-hidden />
            <TooltipHint
              disabled={!current}
              delay={300}
              className="wrap-anywhere"
              render={
                <span className="truncate font-mono" dir="auto">
                  {label}
                </span>
              }
            >
              <span dir="auto">{label}</span>
            </TooltipHint>
            <ChevronDown aria-hidden />
          </TabsTrigger>
        }
      />
      <DropdownMenuContent align="start" localPortal className="w-60">
        {items}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function Dashboard({
  name,
  supported,
}: {
  readonly name: string;
  readonly supported: boolean;
}) {
  const { t } = useTranslation();
  const data = useGet(nodePanel.dashboard.sample$);
  const { latency } = useGet(nodePanel.terminal.terminalView$);
  const fullscreen = useGet(sidebarViewport.active$);
  const rtt = data?.network?.rttMs;
  const ms = rtt === undefined ? latency : Math.round(rtt);
  return (
    <div className="@container grid min-h-0 content-start gap-4 overflow-y-auto p-4 text-xs tabular-nums @lg:p-5">
      <div
        className={cn(
          "flex items-center justify-between gap-2",
          fullscreen && "me-12",
        )}
      >
        <h2 className="text-sm font-medium">
          {t(($) => {
            return $.remoteDevices.dashboard;
          })}
        </h2>
        {ms !== undefined && (
          <span className="flex items-center gap-1.5 text-muted-foreground">
            <span>
              {t(($) => {
                return $.remoteDesktop.latency;
              })}
            </span>
            {t(
              ($) => {
                return $.remoteDevices.latencyMs;
              },
              { ms },
            )}
          </span>
        )}
      </div>
      {!supported || data === null ? (
        <p role="status">
          {t(($) => {
            return $.remoteDevices.usage.unavailable;
          })}
        </p>
      ) : data ? (
        <ResourceDetails data={data} name={name} />
      ) : (
        <Skeleton className="h-36" />
      )}
    </div>
  );
}

function useNode(connectionId: string) {
  const unified = useGet(workspaceModeEnabled$);
  const { t } = useTranslation();
  const devices = useLastResolved(remoteDeviceDirectory$);
  const { device, connection, agent } = terminalDevice(devices, connectionId);
  const mac = useGet(thisMac$);
  const { terminal, desktop } = getNodeCapabilities(
    device,
    connection,
    now(),
    mac,
  );
  const title =
    device?.displayName ??
    t(($) => {
      return $.remoteDevices.title;
    });
  return {
    title,
    unified,
    terminal,
    desktop,
    agent,
    device,
    kind: connection?.kind,
    native: mac !== undefined,
    known: devices !== undefined,
  };
}
function usePopout(tab: NodeTab, connectionId: string, onClose: () => void) {
  // The destination must follow the selection, even before the host attaches.
  const params = useGet(panelRouteParams$);
  const session = useGet(nodePanel.terminal.sessionId$);
  const mac = useGet(thisMac$);
  const open = useSet(openMacViewer$);
  const openAgent = useSet(openMacAgent$);
  if (mac !== undefined && (tab === "terminal" || tab === "desktop")) {
    if (
      !canOpenViewer(mac, tab, connectionId) ||
      (tab === "terminal" && session && !mac?.supportsTerminalSession)
    ) {
      return undefined;
    }
    return () => {
      open(tab, connectionId, tab === "terminal" ? session : undefined);
    };
  }
  if (tab === "agent") {
    const instance = params.get("pnl_agentRef");
    const name = params.get("pnl_agentSession");
    if (instance === null && name && mac?.supportsAgentViewer) {
      if (!mac.computersAvailable) {
        return undefined;
      }
      return () => {
        openAgent(connectionId, name);
        onClose();
      };
    }
    const destination = new URLSearchParams({
      scope: "remote-control",
      localAgent: connectionId,
    });
    if (instance !== null) {
      destination.set("agentRef", instance);
    } else if (name) {
      destination.set("session", name);
    }
    return "/connectors?" + destination.toString();
  }
  return tab === "desktop"
    ? desktopHref(connectionId)
    : tab === "terminal"
      ? "/connectors?scope=remote-control&terminal=" +
        encodeURIComponent(connectionId) +
        (session ? "&session=" + encodeURIComponent(session) : "")
      : undefined;
}
interface SidebarProps {
  readonly connectionId: string;
  readonly onClose: () => void;
}

export function RemoteNodeSidebar(props: SidebarProps) {
  const target = useGet(remotePanel$);
  return target?.connectionId === props.connectionId ? (
    <NodePanel key={target.connectionId} {...props} />
  ) : null;
}

interface Navigation {
  readonly title: string;
  readonly Device: LucideIcon;
  readonly dashboard: string;
  readonly tab: NodeTab;
  readonly others: readonly {
    readonly value: NodeTab;
    readonly Icon: LucideIcon;
    readonly label: string;
  }[];
  readonly desktopMenu: ReactNode;
}
function NodeTabs({
  currentId,
  title,
  Device,
  dashboard,
  tab,
  others,
  desktopMenu,
}: Navigation & { readonly currentId?: string }) {
  const { t } = useTranslation();
  const desktop = t(($) => {
    return $.remoteDesktop.title;
  });
  const connected = !!desktopMenu;
  const dashboardTab = (
    <TabsTrigger
      value="dashboard"
      aria-label={title + " · " + dashboard}
      className={cn(
        "min-w-0 shrink",
        tab !== "dashboard" && "max-w-[42%] shrink-2 @lg:max-w-[34%]",
      )}
    >
      <Device
        aria-hidden
        className={cn(tab !== "dashboard" && "hidden @md:block")}
      />
      <span dir="auto" className="truncate">
        {title}
      </span>
      {currentId && tab === "dashboard" && <ChevronDown aria-hidden />}
    </TabsTrigger>
  );
  const desktopTab = (
    <TabsTrigger
      value="desktop"
      aria-label={desktop}
      className="min-w-0 max-w-36"
    >
      <Monitor aria-hidden />
      <span className="hidden truncate @md:block">{desktop}</span>
      {connected && <ChevronDown aria-hidden />}
    </TabsTrigger>
  );
  return (
    <TabsList
      aria-label={title}
      variant="plain"
      className="h-8 min-w-0 flex-1 justify-start [&>[role=tab]]:px-2 [&>[role=tab]]:text-[13px] [&>[role=tab][data-active]]:bg-transparent [&>[role=tab][data-active]:hover]:bg-state-hover @max-md:[&>[role=tab]]:gap-1 @max-md:[&>[role=tab]]:px-1"
    >
      {currentId && tab === "dashboard" ? (
        <RemoteDeviceSwitcher currentId={currentId} trigger={dashboardTab} />
      ) : (
        <TooltipHint delay={300} side="bottom" render={dashboardTab}>
          {title} · {dashboard}
        </TooltipHint>
      )}
      {currentId && tab !== "dashboard" && (
        <RemoteDeviceSwitcher
          currentId={currentId}
          trigger={
            <Button
              variant="quiet"
              size="icon-xs"
              aria-label={t(($) => {
                return $.remoteDevices.find;
              })}
            >
              <ChevronDown aria-hidden />
            </Button>
          }
        />
      )}
      {tab !== "dashboard" && <span aria-hidden>/</span>}
      {tab === "terminal" && <TerminalTab />}
      {tab === "agent" && <AgentTab />}
      {tab === "project" && <ProjectTab />}
      {tab === "desktop" &&
        (connected ? (
          <DropdownMenu>
            <DropdownMenuTrigger render={desktopTab} />
            <DropdownMenuContent localPortal align="start" className="min-w-52">
              {desktopMenu}
            </DropdownMenuContent>
          </DropdownMenu>
        ) : (
          desktopTab
        ))}
      <span className="flex-1" />
      {others.map(({ value, Icon, label }) => {
        return (
          <TooltipHint
            key={value}
            delay={300}
            side="bottom"
            render={
              <TabsTrigger
                value={value}
                aria-label={label}
                className={
                  connected
                    ? "hidden @xl:inline-flex"
                    : "hidden @lg:inline-flex"
                }
              >
                <Icon aria-hidden />
                <span
                  className={cn(
                    "max-w-24 truncate",
                    connected ? "hidden @5xl:block" : "hidden @3xl:block",
                  )}
                >
                  {label}
                </span>
              </TabsTrigger>
            }
          >
            {label}
          </TooltipHint>
        );
      })}
    </TabsList>
  );
}

interface WindowActions {
  readonly fullscreen: boolean;
  readonly popout: ReturnType<typeof usePopout>;
  readonly onClose: () => void;
}
function WindowMenuItems({ fullscreen, popout, onClose }: WindowActions) {
  const { t } = useTranslation();
  const toggle = useSet(sidebarViewport.toggle$);
  const view = useViewSignal();
  return (
    <>
      {(fullscreen || popout) && <DropdownMenuSeparator />}
      {fullscreen && (
        <DropdownMenuItem
          onClick={() => {
            toggle(view);
          }}
        >
          <Minimize />
          {t(($) => {
            return $.artifacts.actions.exitFullscreen;
          })}
        </DropdownMenuItem>
      )}
      {popout && (
        <DropdownMenuItem
          render={
            typeof popout === "string" ? (
              <a href={popout} target="_blank" rel="noopener noreferrer" />
            ) : undefined
          }
          onClick={typeof popout === "function" ? popout : undefined}
        >
          <ExternalLink />
          {t(($) => {
            return $.artifacts.actions.openNewWindow;
          })}
        </DropdownMenuItem>
      )}
      {fullscreen && (
        <DropdownMenuItem onClick={onClose}>
          <X />
          {t(($) => {
            return $.actions.close;
          })}
        </DropdownMenuItem>
      )}
    </>
  );
}

function NodeOverflow({
  title,
  Device,
  dashboard,
  tab,
  others,
  desktopMenu,
  fullscreen,
  popout,
  onClose,
}: Navigation & WindowActions) {
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);
  const connected = !!desktopMenu;
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            size="icon-sm"
            variant="quiet"
            className={cn(
              !fullscreen && (connected ? "@xl:hidden" : "@lg:hidden"),
            )}
            aria-label={t(($) => {
              return $.settings.shared.moreOptions;
            })}
          />
        }
      >
        <Ellipsis />
      </DropdownMenuTrigger>
      <DropdownMenuContent localPortal align="end" className="w-64">
        <DropdownMenuGroup>
          <DropdownMenuLabel className="truncate">{title}</DropdownMenuLabel>
          {fullscreen && tab !== "dashboard" && (
            <DropdownMenuItem
              onClick={() => {
                select("dashboard");
              }}
            >
              <Device />
              {dashboard}
            </DropdownMenuItem>
          )}
          {others.map(({ value, Icon, label }) => {
            return (
              <DropdownMenuItem
                key={value}
                onClick={() => {
                  select(value);
                }}
              >
                <Icon />
                {label}
              </DropdownMenuItem>
            );
          })}
        </DropdownMenuGroup>
        {fullscreen && tab !== "dashboard" && (
          <>
            <DropdownMenuSeparator />
            {tab === "terminal" && <TerminalTab menuOnly />}
            {tab === "agent" && <AgentTab menuOnly />}
            {tab === "project" && <ProjectTab menuOnly />}
            {desktopMenu}
          </>
        )}

        <WindowMenuItems
          fullscreen={fullscreen}
          popout={popout}
          onClose={onClose}
        />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function NodeControls({
  node,
  tab,
  connectionId,
  onClose,
  popout,
}: SidebarProps & {
  readonly node: ReturnType<typeof useNode>;
  readonly tab: NodeTab;
  readonly popout: ReturnType<typeof usePopout>;
}) {
  const { t } = useTranslation();
  const { title, kind } = node;
  const fullscreen = useGet(sidebarViewport.active$);
  const disconnect = useSet(nodePanel.disconnect$);
  const phase = useGet(nodePanel.desktop.phase$);
  const controlling = phase === "controlling";
  const connected = tab === "desktop" && (controlling || phase === "watching");
  const Device = kind === "android" ? Smartphone : Laptop;
  const dashboard = t(($) => {
    return $.remoteDevices.dashboard;
  });
  const desktop = t(($) => {
    return $.remoteDesktop.title;
  });
  const views = [
    {
      value: "terminal",
      Icon: SquareTerminal,
      label: t(($) => {
        return $.webTerminal.title;
      }),
    },
    { value: "desktop", Icon: Monitor, label: desktop },
    {
      value: "agent",
      Icon: Bot,
      label: t(($) => {
        return $.localAgent.title;
      }),
    },
    {
      value: "project",
      Icon: FolderOpen,
      label: t(($) => {
        return $.projects.projects;
      }),
    },
  ] as const;
  const others = views.filter(({ value }) => {
    return tab !== value && (value === "project" || node[value]);
  });
  const desktopMenu = connected && (
    <DesktopMenu
      connectionId={connectionId}
      signals={nodePanel.desktop}
      active={controlling}
      onClose={disconnect}
    />
  );

  const navigation = { title, Device, dashboard, tab, others, desktopMenu };
  return (
    <PanelHeader
      className={cn(
        "z-20 h-11 min-h-11 gap-1 border-divider px-2 py-1 text-foreground @max-md:gap-0 @max-md:px-1",
        fullscreen &&
          "absolute end-3 top-3 rounded-xl border bg-background/95 px-1 shadow-md",
      )}
    >
      {!fullscreen && (
        <NodeTabs
          {...navigation}
          currentId={node.unified ? node.device?.id : undefined}
        />
      )}
      {connected && (
        <SidebarDesktopControls
          signals={nodePanel.desktop}
          controlling={controlling}
        />
      )}
      {(fullscreen || others.length > 0 || popout) && (
        <NodeOverflow
          {...navigation}
          fullscreen={fullscreen}
          popout={popout}
          onClose={onClose}
        />
      )}
      {!fullscreen && (
        <div
          className={cn(
            "border-divider @lg:ms-1 @lg:border-s @lg:ps-1",
            connected
              ? "@max-xl:[&_[data-slot=panel-open-window]]:hidden"
              : "@max-lg:[&_[data-slot=panel-open-window]]:hidden",
          )}
        >
          <RemotePanelActions sidebar popout={popout} onClose={onClose} />
        </div>
      )}
    </PanelHeader>
  );
}

function NodePanel({ connectionId, onClose }: SidebarProps) {
  const node = useNode(connectionId);
  const { title, terminal, desktop, agent, device, native } = node;
  const requested = useGet(nodePanel.tab$);
  const agentOpen = useGet(nodePanel.agentOpen$);
  const select = useSet(nodePanel.select$);
  const supported = {
    dashboard: true,
    project: true,
    agent,
    desktop,
    terminal,
  };
  // The URL identifies the window before the directory responds. The
  // actual terminal, desktop and agent still require confirmed capability.
  const tab =
    requested && (!node.known || supported[requested])
      ? requested
      : "dashboard";
  const popout = usePopout(tab, connectionId, onClose);
  const disconnect = useSet(nodePanel.disconnect$);
  const terminalOpen = useGet(nodePanel.terminalOpen$);
  const desktopOpen = useGet(nodePanel.desktopOpen$);
  if (
    native &&
    ((requested === "terminal" && (!terminalOpen || !terminal)) ||
      (requested === "desktop" && (!desktopOpen || !desktop)))
  ) {
    return (
      <RemoteViewport sidebar label={title}>
        <PanelHeader className="justify-end">
          <RemotePanelActions sidebar popout={popout} onClose={onClose} />
        </PanelHeader>
        <MacViewerPrompt
          action={requested}
          connectionId={connectionId}
          onConfirm={() => {
            select(requested);
          }}
          onClose={onClose}
        />
      </RemoteViewport>
    );
  }
  return (
    <RemoteViewport sidebar label={title}>
      <Tabs
        value={tab}
        onValueChange={(next) => {
          if (isNodeTab(next)) {
            select(next);
          }
        }}
        render={<PanelBody scrollable={false} />}
        className="relative flex flex-col"
      >
        <NodeControls
          popout={popout}
          node={node}
          tab={tab}
          connectionId={connectionId}
          onClose={onClose}
        />
        <TabsContent value="dashboard" className="min-h-0 overflow-y-auto">
          {node.unified && device && (
            <div className="px-4 pt-4">
              <WorkspaceDeviceControls
                device={device}
                connection={device.connections.find((connection) => {
                  return connection.id === connectionId;
                })}
              />
            </div>
          )}
          <Dashboard name={title} supported={!!device?.supportsResources} />
        </TabsContent>
        <TabsContent value="project" className="flex min-h-0 flex-1 flex-col">
          <ProjectWorkspace />
        </TabsContent>
        {agent && agentOpen && (
          <TabsContent value="agent" className="min-h-0 flex-1">
            <AgentPanel panel={nodePanel.agent} connectionId={connectionId} />
          </TabsContent>
        )}
        {terminal && terminalOpen && (
          <TabsContent value="terminal" keepMounted className="min-h-0 flex-1">
            <RemoteTerminal
              embedded
              signals={nodePanel.terminal}
              connectionId={connectionId}
              onClose={onClose}
            />
          </TabsContent>
        )}
        {desktop && desktopOpen && (
          <TabsContent value="desktop" keepMounted className="min-h-0 flex-1">
            <RemoteDesktop
              embedded
              connectionId={connectionId}
              signals={nodePanel.desktop}
              name={title}
              onClose={disconnect}
            />
          </TabsContent>
        )}
      </Tabs>
    </RemoteViewport>
  );
}
