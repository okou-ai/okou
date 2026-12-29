import { currentCatalogTarget$ } from "../../signals/agent-catalog.ts";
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
  PanelHeading,
  PanelBody,
  PanelHeader,
  PanelTitle,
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
  readonly iconClass: string;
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
  // Keep the menu slot when inactive so switching tabs doesn't move Desktop.
  const trigger = (
    <TabsTrigger
      value="terminal"
      className="min-w-16 max-w-24 shrink gap-1 data-active:hover:bg-state-hover @sm:max-w-56 @xl:min-w-24"
    >
      <SquareTerminal size={15} className={iconClass} />
      <TooltipHint
        disabled={!current}
        delay={300}
        className="wrap-anywhere"
        render={
          <span className="truncate" dir="auto">
            {label}
          </span>
        }
      >
        <span dir="auto">{label}</span>
      </TooltipHint>
      <ChevronDown size={14} className={cn("-mr-1", !active && "invisible")} />
    </TabsTrigger>
  );
  if (!active) {
    return trigger;
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={trigger}
        disabled={phase !== "ready" && phase !== "unavailable"}
      />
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
    return undefined;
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
      if (!nativeAgent.computersAvailable || !name) {
        return undefined;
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

function NodeControls({
  node,
  tab,
}: {
  readonly node: ReturnType<typeof useNode>;
  readonly tab: NodeTab;
}) {
  const { t } = useTranslation();
  const { title, terminal, desktop, agent } = node;
  const iconClass = agent ? "hidden @xl:block" : "hidden @sm:block";
  return (
    <div className="relative z-20 shrink-0 border-b border-divider px-2 py-1 @lg:px-4">
      <TabsList
        aria-label={title}
        variant="plain"
        className={cn(
          "max-w-full justify-start overflow-x-auto [scrollbar-width:none] @max-xl:[&>[role=tab]]:px-1.5",
          agent && "@max-md:[&>[role=tab]]:text-xs",
        )}
      >
        <TabsTrigger value="dashboard" className="min-w-0 @max-sm:shrink">
          <Activity size={15} className={iconClass} />
          <span className="truncate">
            {t(($) => {
              return $.remoteDevices.dashboard;
            })}
          </span>
        </TabsTrigger>
        {terminal && (
          <TerminalTab active={tab === "terminal"} iconClass={iconClass} />
        )}
        {desktop && (
          <TabsTrigger value="desktop" className="min-w-0 @max-sm:shrink">
            <Monitor size={15} className={iconClass} />
            <span className="truncate">
              {t(($) => {
                return $.remoteDesktop.title;
              })}
            </span>
          </TabsTrigger>
        )}
        {agent && <AgentTab active={tab === "agent"} />}
      </TabsList>
    </div>
  );
}

function NodePanel({ connectionId, onClose }: SidebarProps) {
  const node = useNode(connectionId);
  const { title, terminal, desktop, agent, device, kind, native } = node;
  const requested = useGet(nodePanel.tab$);
  const agentOpen = useGet(nodePanel.agentOpen$);
  const select = useSet(nodePanel.select$);
  const supported = { dashboard: true, agent, desktop, terminal };
  const tab = requested && supported[requested] ? requested : "dashboard";
  const disconnect = useSet(nodePanel.disconnect$);
  const terminalOpen = useGet(nodePanel.terminalOpen$);
  const desktopOpen = useGet(nodePanel.desktopOpen$);
  const popout = usePopout(tab, connectionId, onClose);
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
      <PanelHeader className="border-b-0">
        {kind === "android" ? (
          <Smartphone size={18} className="shrink-0" />
        ) : (
          <Laptop size={18} className="shrink-0" />
        )}
        <PanelHeading className="flex items-center gap-2">
          <PanelTitle title={title}>{title}</PanelTitle>
          <NodeStats />
        </PanelHeading>
        <RemotePanelActions sidebar popout={popout} onClose={onClose} />
      </PanelHeader>
      <Tabs
        value={tab}
        onValueChange={(next) => {
          if (isNodeTab(next)) {
            select(next);
          }
        }}
        render={<PanelBody scrollable={false} />}
        className="flex flex-col"
      >
        <NodeControls node={node} tab={tab} />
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
      return undefined;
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
