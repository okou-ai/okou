import { thisMac$, openMacViewer$ } from "../../signals/desktop-computer.ts";
import { MacViewerPrompt } from "./this-mac.tsx";
import { getNodeCapabilities } from "./remote-node-actions.tsx";
import {
  Button,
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
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import {
  nodePanel$,
  type NodeSidebarSignals,
  type NodeTab,
} from "../../signals/remote-node.ts";
import { ResourceDetails } from "./node-resources.tsx";
import { RemoteDesktop, RemotePanelActions } from "./remote-desktop.tsx";
import { RemoteTerminal } from "./remote-terminal.tsx";

function TerminalTab({
  panel,
  active,
}: {
  readonly panel: NodeSidebarSignals;
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const { ids, id, titles, phase } = useGet(panel.terminal.terminalView$);
  const send = useSet(panel.terminal.terminalAction$);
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
      <SquareTerminal size={15} />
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

function NodeStats({
  signals,
  resourceId,
}: {
  readonly signals: NodeSidebarSignals;
  readonly resourceId?: string;
}) {
  const { t } = useTranslation();
  const { latency } = useGet(signals.terminal.terminalView$);
  const mount = useSet(signals.dashboard.mountResources$);
  const data = useGet(signals.dashboard.sample$);
  const rtt = data?.network?.rttMs;
  const ms = rtt === undefined ? latency : Math.round(rtt);
  return (
    <div
      key={resourceId}
      ref={resourceId ? mount : undefined}
      data-connection-id={resourceId}
      className="flex shrink-0 items-center gap-2 text-xs tabular-nums text-muted-foreground @md:gap-4"
    >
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
  signals,
  supported,
}: {
  readonly signals: NodeSidebarSignals["dashboard"];
  readonly name: string;
  readonly supported: boolean;
}) {
  const { t } = useTranslation();
  const data = useGet(signals.sample$);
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
  const device = devices?.find((item) => {
    return item.connections.some((c) => {
      return c.id === connectionId;
    });
  });
  const connection = device?.connections.find((c) => {
    return c.id === connectionId;
  });
  const { terminal, desktop } = getNodeCapabilities(
    device,
    connection,
    now(),
    useGet(thisMac$),
  );
  const title =
    device?.displayName ??
    t(($) => {
      return $.remoteDevices.title;
    });
  return { title, terminal, desktop, device, kind: connection?.kind };
}
function usePopout(
  tab: NodeTab,
  connectionId: string,
  panel: NodeSidebarSignals,
) {
  const session = useGet(panel.terminal.terminalView$).id;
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
  const panel = useGet(nodePanel$);
  const native = useGet(thisMac$) !== undefined;
  if (native && panel?.connectionId === props.connectionId) {
    return <MacNodePanel key={panel.connectionId} {...props} panel={panel} />;
  }
  return panel?.connectionId === props.connectionId ? (
    <NodePanel key={panel.connectionId} {...props} panel={panel} />
  ) : null;
}

function NodeHeader({
  node,
  panel,
  href,
  onClose,
}: {
  readonly node: ReturnType<typeof useNode>;
  readonly panel: NodeSidebarSignals;
  readonly href?: string;
  readonly onClose: () => void;
}) {
  const { kind, title, device } = node;
  return (
    <header className={cn(panelHeaderClassName, "border-b-0")}>
      {kind === "android" ? (
        <Smartphone size={18} className="shrink-0" />
      ) : (
        <Laptop size={18} className="shrink-0" />
      )}
      <h2 title={title} className="truncate text-sm font-medium">
        {title}
      </h2>
      <NodeStats
        resourceId={device?.supportsResources ? device.id : undefined}
        signals={panel}
      />
      <div className="ml-auto flex shrink-0">
        <RemotePanelActions href={href} onClose={onClose} />
      </div>
    </header>
  );
}

function MacNodePanel({
  panel,
  connectionId,
  onClose,
}: SidebarProps & { readonly panel: NodeSidebarSignals }) {
  const { t } = useTranslation();
  const node = useNode(connectionId);
  const open = useSet(openMacViewer$);
  const requested = useGet(panel.tab$);
  if (requested === "terminal" || requested === "desktop") {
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
      aria-label={node.title}
      className={cn(panelSurfaceClassName, "@container")}
    >
      <NodeHeader node={node} panel={panel} onClose={onClose} />
      <div className="flex items-center gap-1 border-b border-divider px-3 py-1">
        <span className="mr-auto flex items-center gap-1 text-sm font-medium">
          <Activity size={15} />
          {t(($) => {
            return $.remoteDevices.dashboard;
          })}
        </span>
        {node.terminal && (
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
        {node.desktop && (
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
      <div className="min-h-0 flex-1 overflow-y-auto">
        <Dashboard
          name={node.title}
          signals={panel.dashboard}
          supported={!!node.device?.supportsResources}
        />
      </div>
    </section>
  );
}

function NodePanel({
  panel,
  connectionId,
  onClose,
}: SidebarProps & { readonly panel: NodeSidebarSignals }) {
  const { t } = useTranslation();
  const node = useNode(connectionId);
  const { title, terminal, desktop, device } = node;
  const cwd = useGet(panel.cwd$);
  const requested = useGet(panel.tab$);
  const select = useSet(panel.select$);
  const tab =
    (requested === "desktop" && !desktop) ||
    (requested === "terminal" && !terminal)
      ? "dashboard"
      : (requested ?? "dashboard");
  const disconnect = useSet(panel.disconnect$);
  const terminalOpen = useGet(panel.terminalOpen$);
  const desktopOpen = useGet(panel.desktopOpen$);
  const href = usePopout(tab, connectionId, panel);
  return (
    <section
      aria-label={title}
      className={cn(panelSurfaceClassName, "@container")}
    >
      <NodeHeader node={node} panel={panel} href={href} onClose={onClose} />
      <Tabs
        value={tab}
        onValueChange={(next) => {
          if (
            next === "dashboard" ||
            next === "terminal" ||
            next === "desktop"
          ) {
            select(next);
          }
        }}
        className="flex min-h-0 flex-1 flex-col"
      >
        <div className="relative z-20 shrink-0 border-b border-divider px-2 py-1 @lg:px-4">
          <TabsList
            aria-label={title}
            variant="plain"
            className="max-w-full justify-start overflow-x-auto [scrollbar-width:none]"
          >
            <TabsTrigger value="dashboard">
              <Activity size={15} />
              <span className="truncate">
                {t(($) => {
                  return $.remoteDevices.dashboard;
                })}
              </span>
            </TabsTrigger>
            {terminal && (
              <TerminalTab panel={panel} active={tab === "terminal"} />
            )}
            {desktop && (
              <TabsTrigger value="desktop">
                <Monitor size={15} />
                {t(($) => {
                  return $.remoteDesktop.title;
                })}
              </TabsTrigger>
            )}
          </TabsList>
        </div>
        <TabsContent value="dashboard" className="min-h-0 overflow-y-auto">
          <Dashboard
            name={title}
            signals={panel.dashboard}
            supported={!!device?.supportsResources}
          />
        </TabsContent>
        {terminal && terminalOpen && (
          <TabsContent value="terminal" keepMounted className="min-h-0 flex-1">
            <RemoteTerminal
              cwd={cwd}
              embedded
              signals={panel.terminal}
              name={title}
              connectionId={connectionId}
              onClose={onClose}
            />
          </TabsContent>
        )}
        {desktop && (desktopOpen || tab === "desktop") && (
          <TabsContent value="desktop" keepMounted className="min-h-0 flex-1">
            <RemoteDesktop
              embedded
              connectionId={connectionId}
              signals={panel.desktop}
              name={title}
              onClose={disconnect}
            />
          </TabsContent>
        )}
      </Tabs>
    </section>
  );
}
