import { currentCatalogTarget$ } from "../../signals/agent-catalog.ts";
import type { ReactNode } from "react";
import { RemoteViewport } from "./remote-viewport.tsx";
import {
  thisMac$,
  openMacAgent$,
  openMacViewer$,
} from "../../signals/desktop-computer.ts";
import { MacViewerPrompt } from "./mac-viewer-prompt.tsx";
import { AgentTab, AgentPanel } from "./remote-agent.tsx";
import { getNodeCapabilities } from "./remote-node-actions.tsx";
import {
  Panel,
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
import {
  nodePanel,
  remotePanel$,
  type NodeTab,
} from "../../signals/remote-node.ts";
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
    terminal,
    desktop,
    agent,
    device,
    kind: connection?.kind,
    native: mac !== undefined,
  };
}
function usePopout(tab: NodeTab, connectionId: string, onClose: () => void) {
  const target = useGet(currentCatalogTarget$);
  const requested = useGet(nodePanel.terminal.sessionId$);
  const session = useGet(nodePanel.terminal.terminalView$).id;
  const agent = useGet(nodePanel.agent.view$);
  const mac = useGet(thisMac$);
  const open = useSet(openMacViewer$);
  const openAgent = useSet(openMacAgent$);
  const nativeAgent = selectNativeAgent(target, mac);
  // While the host confirms a switch, a generic pop-out could pick another shell.
  if (tab === "terminal" && requested && requested !== session) {
    return null;
  }
  if (mac !== undefined && (tab === "terminal" || tab === "desktop")) {
    if (tab === "terminal" && session && !mac?.supportsTerminalSession) {
      return undefined;
    }
    return () => {
      open(tab, connectionId, tab === "terminal" ? session : undefined);
    };
  }
  if (tab === "agent") {
    if (nativeAgent) {
      const name = agent.name;
      if (!nativeAgent.computersAvailable) {
        return undefined;
      }
      if (!name) {
        return null;
      }
      return () => {
        openAgent(connectionId, name);
        // The native Agent takes over the named session from the panel.
        onClose();
      };
    }
    return browserAgentLink(connectionId, agent.name, target);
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

function isNodeTab(value: unknown): value is NodeTab {
  return (
    value === "dashboard" ||
    value === "terminal" ||
    value === "agent" ||
    value === "desktop"
  );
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
  title,
  Device,
  dashboard,
  tab,
  others,
  desktopMenu,
}: Navigation) {
  const { t } = useTranslation();
  const desktop = t(($) => {
    return $.remoteDesktop.title;
  });
  const connected = !!desktopMenu;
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
      className={cn(
        "h-8 min-w-0 flex-1 justify-start [&>[role=tab]]:px-2 [&>[role=tab]]:text-[13px] [&>[role=tab][data-active]]:bg-transparent [&>[role=tab][data-active]:hover]:bg-state-hover @max-md:[&>[role=tab]]:gap-1 @max-md:[&>[role=tab]]:px-1",
        tab !== "dashboard" &&
          "text-on-filled/40 [&>[role=tab]]:text-on-filled/70 [&>[role=tab][data-active]]:text-on-filled [&>[role=tab]:hover]:bg-on-filled/10 [&>[role=tab]:hover]:text-on-filled",
      )}
    >
      <TooltipHint
        delay={300}
        side="bottom"
        render={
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
          </TabsTrigger>
        }
      >
        {title} · {dashboard}
      </TooltipHint>
      {tab !== "dashboard" && <span aria-hidden>/</span>}
      {tab === "terminal" && <TerminalTab />}
      {tab === "agent" && <AgentTab />}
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
                    connected ? "hidden @4xl:block" : "hidden @2xl:block",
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
      {(fullscreen || popout !== undefined) && <DropdownMenuSeparator />}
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
      {popout !== undefined && (
        <DropdownMenuItem
          disabled={popout === null}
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
              (fullscreen || tab !== "dashboard") &&
                "text-on-filled/70 hover:bg-on-filled/10 hover:text-on-filled",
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
}: SidebarProps & {
  readonly node: ReturnType<typeof useNode>;
  readonly tab: NodeTab;
}) {
  const { t } = useTranslation();
  const { title, kind } = node;
  const fullscreen = useGet(sidebarViewport.active$);
  const popout = usePopout(tab, connectionId, onClose);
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
  ] as const;
  const others = views.filter(({ value }) => {
    return node[value] && tab !== value;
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
        tab !== "dashboard" && "border-on-filled/15 bg-[#000000]",
        fullscreen &&
          "absolute end-3 top-3 rounded-xl border border-on-filled/15 bg-[#242321]/95 px-1 shadow-md",
      )}
    >
      {!fullscreen && <NodeTabs {...navigation} />}
      {connected && (
        <SidebarDesktopControls
          signals={nodePanel.desktop}
          controlling={controlling}
        />
      )}
      {(fullscreen || others.length > 0 || popout !== undefined) && (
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
            "@lg:ms-1 @lg:border-s @lg:ps-1",
            tab === "dashboard"
              ? "border-divider"
              : "border-on-filled/15 [&_:is(a,button)]:text-on-filled/70 [&_:is(a,button):hover]:bg-on-filled/10 [&_:is(a,button):hover]:text-on-filled",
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
  const supported = { dashboard: true, agent, desktop, terminal };
  const tab = requested && supported[requested] ? requested : "dashboard";
  const disconnect = useSet(nodePanel.disconnect$);
  const terminalOpen = useGet(nodePanel.terminalOpen$);
  const desktopOpen = useGet(nodePanel.desktopOpen$);
  if (
    native &&
    ((requested === "terminal" && (!terminalOpen || !terminal)) ||
      (requested === "desktop" && (!desktopOpen || !desktop)))
  ) {
    return (
      <Panel aria-label={title}>
        <MacViewerPrompt
          action={requested}
          connectionId={connectionId}
          onConfirm={() => {
            select(requested);
          }}
          onClose={onClose}
        />
      </Panel>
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
          node={node}
          tab={tab}
          connectionId={connectionId}
          onClose={onClose}
        />
        <TabsContent value="dashboard" className="min-h-0 overflow-y-auto">
          <Dashboard name={title} supported={!!device?.supportsResources} />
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

function browserAgentLink(
  connectionId: string,
  name: string | undefined,
  target: { name: string; instanceId: string } | null | undefined,
) {
  if (target !== undefined) {
    if (!target || target.name !== name) {
      return null;
    }
    return (
      "/connectors?" +
      new URLSearchParams({
        scope: "remote-control",
        localAgent: connectionId,
        agentRef: target.instanceId,
      }).toString()
    );
  }
  const params = new URLSearchParams({
    scope: "remote-control",
    localAgent: connectionId,
  });
  if (name) {
    params.set("session", name);
  }
  return "/connectors?" + params.toString();
}

function selectNativeAgent<T extends { supportsAgentViewer?: boolean }>(
  target: unknown,
  mac: T | null | undefined,
) {
  return target === undefined && mac?.supportsAgentViewer ? mac : undefined;
}
