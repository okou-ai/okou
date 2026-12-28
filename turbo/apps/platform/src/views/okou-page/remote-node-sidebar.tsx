import { thisMac$, openMacViewer$ } from "../../signals/desktop-computer.ts";
import { MacViewerPrompt } from "./mac-viewer-prompt.tsx";
import { useTogglePanelFullscreen } from "./use-panel-actions.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { agentPanel } from "../../signals/remote-agent.ts";
import { AgentTab, AgentPanel } from "./remote-agent.tsx";
import { getNodeCapabilities } from "./remote-node-actions.tsx";
import {
  Button,
  FullscreenPanel,
  panelHeaderClassName,
  cn,
  panelSurfaceClassName,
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
} from "@okouai/ui";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
  Activity,
  Check,
  ChevronDown,
  Cpu,
  Laptop,
  MemoryStick,
  Monitor,
  Plus,
  Smartphone,
  SquareTerminal,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { now } from "../../lib/time.ts";
import { usedPercent } from "../../signals/node-resources.ts";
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
import { RemoteDesktop, RemotePanelActions } from "./remote-desktop.tsx";
import { RemoteTerminal } from "./remote-terminal.tsx";

function TerminalTab({
  active,
  iconClass,
}: {
  readonly iconClass?: string;
  readonly active: boolean;
}) {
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
  const content = (
    <>
      <SquareTerminal size={15} className={iconClass} />
      <span className="truncate" dir="auto">
        {label}
      </span>
    </>
  );
  if (!active) {
    return (
      <TabsTrigger value="terminal" className="min-w-20 shrink">
        {content}
      </TabsTrigger>
    );
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <TabsTrigger
            value="terminal"
            className="min-w-20 shrink data-active:hover:bg-state-hover"
          />
        }
        disabled={phase !== "ready" && phase !== "unavailable"}
      >
        {content}
        <ChevronDown size={14} />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" localPortal className="w-60">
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
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function NodeStats() {
  const { t } = useTranslation();
  const { latency } = useGet(nodePanel.terminal.terminalView$);
  const data = useGet(nodePanel.dashboard.sample$);
  const rtt = data?.network?.rttMs;
  const ms = rtt === undefined ? latency : Math.round(rtt);
  return (
    <div className="flex shrink-0 items-center gap-2 text-xs tabular-nums text-muted-foreground @md:gap-4">
      {ms !== undefined && (
        <span className="inline-flex items-center gap-1.5">
          <span className="size-1.5 rounded-full bg-emerald-500" />
          {t(
            ($) => {
              return $.remoteDevices.latencyMs;
            },
            { ms },
          )}
        </span>
      )}
      {data && (
        <>
          <span
            title={t(($) => {
              return $.remoteDevices.usage.cpuUsage;
            })}
            className="inline-flex items-center gap-1"
          >
            <Cpu size={14} />
            {100 - data.cpuIdle}%
          </span>
          {data.memoryTotal > 0 && (
            <span
              title={t(($) => {
                return $.remoteDevices.usage.memoryUsage;
              })}
              className="inline-flex items-center gap-1"
            >
              <MemoryStick size={14} />
              {usedPercent(data.memoryAvailable, data.memoryTotal)}%
            </span>
          )}
        </>
      )}
    </div>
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
  return (
    <div className="@container grid min-h-0 content-start gap-4 overflow-y-auto p-4 text-xs tabular-nums @lg:p-5">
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
  const enabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.LocalCodingAgents];
  const { device, connection, agent } = terminalDevice(
    devices,
    connectionId,
    enabled,
  );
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
function usePopout(tab: NodeTab, connectionId: string) {
  const session = useGet(nodePanel.terminal.terminalView$).id;
  const agent = useGet(agentPanel.view$);
  if (tab === "agent") {
    const params = new URLSearchParams({
      scope: "remote-control",
      localAgent: connectionId,
    });
    if (agent.name) {
      params.set("session", agent.name);
    }
    return "/connectors?" + params.toString();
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
  const mode = useGet(nodePanel.fullscreen.mode$);
  const toggle = useTogglePanelFullscreen(
    mode === "windowed"
      ? nodePanel.fullscreen.enter$
      : nodePanel.fullscreen.exit$,
  );
  return target?.connectionId === props.connectionId ? (
    <FullscreenPanel
      fullscreen={mode === "immersive"}
      onKeyDownCapture={(event) => {
        // Consume Escape before the terminal can forward it to the Agent.
        if (
          mode === "immersive" &&
          event.key === "Escape" &&
          !event.defaultPrevented &&
          !event.nativeEvent.isComposing &&
          event.keyCode !== 229 &&
          event.target instanceof Element &&
          event.currentTarget.contains(event.target) &&
          !event.target.closest(
            '[role="menu"], [role="dialog"], [role="listbox"]',
          )
        ) {
          event.preventDefault();
          event.stopPropagation();
          toggle();
        }
      }}
    >
      <NodePanel
        key={target.connectionId}
        {...props}
        fullscreen={{ active: mode !== "windowed", toggle }}
      />
    </FullscreenPanel>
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

function NodeControls({
  node,
  tab,
  connectionId,
}: {
  readonly node: ReturnType<typeof useNode>;
  readonly tab: NodeTab;
  readonly connectionId: string;
}) {
  const { t } = useTranslation();
  const open = useSet(openMacViewer$);
  const { title, terminal, desktop, agent, native } = node;
  const iconClass = agent ? "hidden @lg:block" : undefined;
  return (
    <div
      className={cn(
        "relative z-20 shrink-0 border-b border-divider px-2 py-1 @lg:px-4",
        native && "flex items-center gap-1",
      )}
    >
      <TabsList
        aria-label={title}
        variant="plain"
        className={cn(
          "max-w-full justify-start overflow-x-auto [scrollbar-width:none]",
          agent && "w-full justify-between @max-lg:[&>[role=tab]]:px-1.5",
        )}
      >
        <TabsTrigger value="dashboard">
          <Activity size={15} className={iconClass} />
          <span className="truncate">
            {t(($) => {
              return $.remoteDevices.dashboard;
            })}
          </span>
        </TabsTrigger>
        {!native && terminal && (
          <TerminalTab active={tab === "terminal"} iconClass={iconClass} />
        )}
        {!native && desktop && (
          <TabsTrigger value="desktop">
            <Monitor size={15} className={iconClass} />
            {t(($) => {
              return $.remoteDesktop.title;
            })}
          </TabsTrigger>
        )}
        {agent && <AgentTab active={tab === "agent"} />}
      </TabsList>
      {native && terminal && (
        <Button
          variant="quiet"
          size="sm"
          onClick={() => {
            open("terminal", connectionId);
          }}
        >
          <SquareTerminal size={15} />
          {t(($) => {
            return $.webTerminal.title;
          })}
        </Button>
      )}
      {native && desktop && (
        <Button
          variant="quiet"
          size="sm"
          onClick={() => {
            open("desktop", connectionId);
          }}
        >
          <Monitor size={15} />
          {t(($) => {
            return $.remoteDesktop.title;
          })}
        </Button>
      )}
    </div>
  );
}

function NodePanel({
  connectionId,
  onClose,
  fullscreen,
}: SidebarProps & {
  readonly fullscreen: { active: boolean; toggle: () => void };
}) {
  const containerRef = useSet(nodePanel.fullscreen.containerRef$);
  const node = useNode(connectionId);
  const { title, terminal, desktop, agent, device, kind, native } = node;
  const cwd = useGet(nodePanel.cwd$);
  const requested = useGet(nodePanel.tab$);
  const agentOpen = useGet(nodePanel.agentOpen$);
  const select = useSet(nodePanel.select$);
  const supported = { dashboard: true, agent, desktop, terminal };
  const tab = requested && supported[requested] ? requested : "dashboard";
  const disconnect = useSet(nodePanel.disconnect$);
  const terminalOpen = useGet(nodePanel.terminalOpen$);
  const desktopOpen = useGet(nodePanel.desktopOpen$);
  const href = usePopout(tab, connectionId);
  if (native && (requested === "terminal" || requested === "desktop")) {
    return (
      <MacViewerPrompt
        action={requested}
        connectionId={connectionId}
        onClose={onClose}
      />
    );
  }
  return (
    <section
      ref={containerRef}
      aria-label={title}
      className={cn(panelSurfaceClassName, "@container")}
    >
      <header className={cn(panelHeaderClassName, "border-b-0")}>
        {kind === "android" ? (
          <Smartphone size={18} className="shrink-0" />
        ) : (
          <Laptop size={18} className="shrink-0" />
        )}
        <h2 title={title} className="truncate text-sm font-medium">
          {title}
        </h2>
        <NodeStats />
        <div className="ml-auto flex shrink-0">
          <RemotePanelActions
            href={href}
            onClose={onClose}
            fullscreen={fullscreen}
          />
        </div>
      </header>
      <Tabs
        value={tab}
        onValueChange={(next) => {
          if (isNodeTab(next)) {
            select(next);
          }
        }}
        className="flex min-h-0 flex-1 flex-col"
      >
        <NodeControls node={node} tab={tab} connectionId={connectionId} />
        <TabsContent value="dashboard" className="min-h-0 overflow-y-auto">
          <Dashboard name={title} supported={!!device?.supportsResources} />
        </TabsContent>
        {agent && agentOpen && (
          <TabsContent value="agent" className="min-h-0 flex-1">
            <AgentPanel cwd={cwd} connectionId={connectionId} />
          </TabsContent>
        )}
        {!native && terminal && terminalOpen && (
          <TabsContent value="terminal" keepMounted className="min-h-0 flex-1">
            <RemoteTerminal
              embedded
              signals={nodePanel.terminal}
              connectionId={connectionId}
              onClose={onClose}
            />
          </TabsContent>
        )}
        {!native && desktop && (desktopOpen || tab === "desktop") && (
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
    </section>
  );
}
