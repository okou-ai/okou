import { useNodeCapabilities } from "./remote-node-actions.tsx";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  Skeleton,
  cn,
} from "@okouai/ui";
import {
  useGet,
  useSet,
  useLastResolved,
  useLastLoadable,
} from "ccstate-react";
import {
  Activity,
  Check,
  ChevronDown,
  Cpu,
  Laptop,
  MemoryStick,
  Monitor,
  Plus,
  SquareTerminal,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { now } from "../../lib/time.ts";
import { usedPercent } from "../../signals/node-resources.ts";
import { desktopHref } from "../../signals/remote-desktop.ts";
import {
  remoteDeviceDirectory$,
  remoteHostStatus$,
  mountRemoteHostStatus$,
} from "../../signals/remote-devices.ts";
import type { NodeSidebarSignals, NodeTab } from "../../signals/remote-node.ts";
import type { TerminalSignals } from "../../signals/remote-terminal.ts";
import { ResourceDetails } from "./node-resources.tsx";
import { RemoteDesktop, RemotePanelActions } from "./remote-desktop.tsx";
import { RemoteTerminal } from "./remote-terminal.tsx";

const tabStyle =
  "flex min-w-0 items-center gap-1.5 border-b-2 border-transparent py-2.5 text-[13px] font-medium text-muted-foreground hover:text-foreground aria-pressed:border-foreground aria-pressed:text-foreground [&_svg]:shrink-0";

function TerminalTab({
  panel,
  active,
}: {
  readonly panel: NodeSidebarSignals;
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const { ids, id, titles, phase } = useGet(panel.terminal.terminalView$);
  const select = useSet(panel.select$);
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
  const current = active && id && ids.includes(id) ? id : first;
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
      <button
        type="button"
        className={tabStyle}
        onClick={() => {
          select("terminal");
        }}
      >
        {content}
      </button>
    );
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        className={tabStyle}
        aria-pressed
        disabled={phase !== "ready" && phase !== "unavailable"}
      >
        {content}
        <ChevronDown size={14} />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" className="w-60">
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
  connectionId,
  resourceId,
}: {
  readonly signals: TerminalSignals;
  readonly connectionId: string;
  readonly resourceId?: string;
}) {
  const { t } = useTranslation();
  const hosts = useLastLoadable(remoteHostStatus$);
  const host =
    hosts.state === "hasData" ? hosts.data?.get(connectionId) : undefined;
  const { latency } = useGet(signals.terminalView$);
  const ms =
    latency ?? (host?.status === "online" ? host.ablyLatencyMs : undefined);
  const mount = useSet(signals.resources.mountResources$);
  const data = useGet(signals.resources.sample$);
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
  desktopUpdateRequired,
}: {
  readonly signals: TerminalSignals;
  readonly name: string;
  readonly supported: boolean;
  readonly desktopUpdateRequired: boolean;
}) {
  const { t } = useTranslation();
  const data = useGet(signals.resources.sample$);
  return (
    <div className="@container grid min-h-0 content-start gap-4 overflow-y-auto p-4 text-xs tabular-nums @lg:p-5">
      {desktopUpdateRequired && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.remoteDesktop.unsupported;
          })}
        </p>
      )}
      {!supported || data === null ? (
        <p role="status">
          {t(($) => {
            return $.remoteDevices.usage.unavailable;
          })}
        </p>
      ) : data ? (
        <ResourceDetails
          sidebar
          city$={signals.resources.relayCity$}
          data={data}
          name={name}
        />
      ) : (
        <Skeleton className="h-36" />
      )}
    </div>
  );
}

function useNode(connectionId: string, name?: string) {
  const { t } = useTranslation();
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find((item) => {
    return item.connections.some((c) => {
      return c.kind === "desktop" && c.id === connectionId;
    });
  });
  const connection = device?.connections.find((c) => {
    return c.id === connectionId;
  });
  const { terminal, desktop } = useNodeCapabilities(device, connection, now());
  const title =
    device?.displayName ??
    name ??
    t(($) => {
      return $.remoteDevices.title;
    });
  return { title, terminal, desktop, device };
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
export function RemoteNodeSidebar({
  panel,
  connectionId,
  cwd,
  initial,
  name,
  onClose,
}: {
  readonly panel: NodeSidebarSignals;
  readonly connectionId: string;
  readonly initial: NodeTab;
  readonly cwd?: string;
  readonly name?: string;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const { title, terminal, desktop, device } = useNode(connectionId, name);
  const mount = useSet(panel.mount$);
  const monitor = useSet(mountRemoteHostStatus$);
  // A keyed replacement renders before the previous panel releases its refs.
  // Never carry a live desktop into a different node's initial render.
  const owner = initial + connectionId;
  const current = useGet(panel.owner$) === owner;
  const selected = useGet(panel.tab$);
  const requested = current && selected ? selected : initial;
  const tab =
    (requested === "desktop" && !desktop) ||
    (requested === "terminal" && !terminal)
      ? "dashboard"
      : requested;
  const select = useSet(panel.select$);
  const disconnect = useSet(panel.disconnect$);
  const desktopOpen = useGet(panel.desktopOpen$) && current;
  const href = usePopout(tab, connectionId, panel);
  return (
    <section
      ref={mount}
      data-tab={initial}
      data-owner={owner}
      aria-label={title}
      className="@container flex min-h-0 min-w-0 flex-1 flex-col bg-background"
    >
      <header
        ref={monitor}
        className="flex min-h-14 shrink-0 items-center gap-2 px-3 @lg:px-5"
      >
        <Laptop size={18} className="shrink-0" />
        <h2 title={title} className="truncate text-sm font-medium">
          {title}
        </h2>
        <NodeStats
          connectionId={connectionId}
          resourceId={device?.supportsResources ? device.id : undefined}
          signals={panel.terminal}
        />
        <div className="ml-auto flex shrink-0">
          <RemotePanelActions href={href} onClose={onClose} />
        </div>
      </header>
      <div className="flex shrink-0 items-center gap-4 border-b border-divider px-3 @lg:gap-6 @lg:px-5">
        <button
          type="button"
          className={tabStyle}
          aria-pressed={tab === "dashboard"}
          onClick={() => {
            select("dashboard");
          }}
        >
          <Activity size={15} />
          <span className="truncate">
            {t(($) => {
              return $.remoteDevices.dashboard;
            })}
          </span>
        </button>
        {terminal && <TerminalTab panel={panel} active={tab === "terminal"} />}
        {desktop && (
          <button
            type="button"
            className={cn(tabStyle, "shrink-0")}
            aria-pressed={tab === "desktop"}
            onClick={() => {
              select("desktop");
            }}
          >
            <Monitor size={15} />
            {t(($) => {
              return $.remoteDesktop.title;
            })}
          </button>
        )}
      </div>
      {tab === "dashboard" && (
        <Dashboard
          name={title}
          signals={panel.terminal}
          supported={!!device?.supportsResources}
          desktopUpdateRequired={!!device?.desktopUpdateRequired}
        />
      )}
      {terminal && (
        <div hidden={tab !== "terminal"} className="min-h-0 flex-1">
          <RemoteTerminal
            cwd={cwd}
            embedded
            signals={panel.terminal}
            name={title}
            connectionId={connectionId}
            onClose={onClose}
          />
        </div>
      )}
      {desktop && (desktopOpen || tab === "desktop") && (
        <div hidden={tab !== "desktop"} className="min-h-0 flex-1">
          <RemoteDesktop
            embedded
            connectionId={connectionId}
            signals={panel.desktop}
            name={title}
            onClose={disconnect}
          />
        </div>
      )}
    </section>
  );
}
