import { RemoteSessionBar } from "./remote-session-bar.tsx";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  cn,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import {
  Activity,
  ArrowDown,
  ArrowDownUp,
  ArrowUp,
  Check,
  ChevronDown,
  Cpu,
  Ellipsis,
  MemoryStick,
  Plus,
  SquareTerminal,
  Terminal,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { closeRemotePanel$ } from "../../signals/remote-desktop.ts";
import {
  standaloneTerminal,
  type TerminalSignals,
} from "../../signals/remote-terminal.ts";
import { RemotePanelActions } from "./remote-desktop.tsx";
import { usedPercent } from "../../signals/node-resources.ts";
import { transferRate } from "./node-resources.tsx";

interface TerminalProps {
  readonly cwd?: string;
  readonly connectionId: string;
  readonly name: string;
  readonly signals: TerminalSignals;
  readonly onClose: () => void;
  readonly popout?: boolean;
  readonly embedded?: boolean;
}

function useTerminalDevice(connectionId: string) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  return devices?.find((item) => {
    return item.connections.some((c) => {
      return c.id === connectionId;
    });
  });
}

export function StandaloneTerminal({
  connectionId,
  popout,
}: Pick<TerminalProps, "connectionId" | "popout">) {
  const { t } = useTranslation();
  const close = useSet(closeRemotePanel$);
  const device = useTerminalDevice(connectionId);
  return (
    <RemoteTerminal
      connectionId={connectionId}
      name={
        device?.displayName ??
        t(($) => {
          return $.webTerminal.title;
        })
      }
      signals={standaloneTerminal}
      onClose={close}
      popout={popout}
    />
  );
}

function TerminalStats({
  signals,
  connectionId,
}: Pick<TerminalProps, "connectionId" | "signals">) {
  const { t } = useTranslation();
  const { latency } = useGet(signals.terminalView$);
  const device = useTerminalDevice(connectionId);
  const mount = useSet(signals.resources.mountResources$);
  const data = useGet(signals.resources.sample$);
  return (
    <div className="flex shrink-0 items-center gap-3 px-1 font-mono text-xs tabular-nums text-muted-foreground">
      <span
        title={t(($) => {
          return $.remoteDesktop.latency;
        })}
        className="flex items-center gap-1"
      >
        <Activity size={14} className="text-emerald-600" />
        {latency === undefined
          ? "—"
          : t(
              ($) => {
                return $.remoteDevices.latencyMs;
              },
              { ms: latency },
            )}
      </span>
      {device?.supportsResources && (
        <div
          ref={mount}
          data-connection-id={connectionId}
          className="hidden items-center gap-3 @[26rem]:flex"
        >
          <span
            className="flex items-center gap-1"
            title={t(($) => {
              return $.remoteDevices.usage.cpuUsage;
            })}
          >
            <Cpu size={14} />
            {data ? `${100 - data.cpuIdle}%` : "—"}
          </span>
          <span
            className="flex items-center gap-1"
            title={t(($) => {
              return $.remoteDevices.usage.memoryUsage;
            })}
          >
            <MemoryStick size={14} />
            {data && data.memoryTotal > 0
              ? `${usedPercent(data.memoryAvailable, data.memoryTotal)}%`
              : "—"}
          </span>
          <span
            className="hidden items-center gap-1 @[30rem]:flex @[40rem]:hidden"
            title={t(($) => {
              return $.remoteDevices.usage.network;
            })}
          >
            <ArrowDownUp size={12} />
            {data ? transferRate(data.rx + data.tx) : "—"}
          </span>
          <span
            className="hidden items-center gap-1 @[40rem]:flex"
            title={t(($) => {
              return $.remoteDevices.usage.download;
            })}
          >
            <ArrowDown size={12} />
            {data ? transferRate(data.rx) : "—"}
          </span>
          <span
            className="hidden items-center gap-1 @[40rem]:flex"
            title={t(($) => {
              return $.remoteDevices.usage.upload;
            })}
          >
            <ArrowUp size={12} />
            {data ? transferRate(data.tx) : "—"}
          </span>
        </div>
      )}
    </div>
  );
}

function Sessions({
  signals,
  embedded,
}: Pick<TerminalProps, "signals" | "embedded">) {
  const { t } = useTranslation();
  const { id: current, ids, titles, control } = useGet(signals.terminalView$);
  const send = useSet(signals.terminalAction$);
  const create = t(($) => {
    return $.webTerminal.create;
  });
  const multiple = ids.length > 1;
  const tabs = ids.map((id, index) => {
    const title =
      titles?.[id]?.trim() ||
      t(
        ($) => {
          return $.webTerminal.numbered;
        },
        { number: index + 1 },
      );
    return {
      id,
      title,
      select: () => {
        send({ type: "attach", id });
      },
    };
  });
  return (
    <>
      {!embedded && multiple && (
        <div className="flex h-9 shrink-0 items-center gap-1 bg-[#141416] px-2 text-[13px] text-white/70">
          <div className="flex min-w-0 items-center gap-0.5 overflow-x-auto">
            {tabs.map(({ id, title, select }) => {
              return (
                <button
                  key={id}
                  type="button"
                  title={title}
                  aria-pressed={id === current}
                  onClick={select}
                  className={cn(
                    "flex h-8 max-w-44 shrink-0 items-center gap-2 rounded-t-lg border-t-2 border-transparent px-3 hover:bg-white/10",
                    id === current &&
                      "mt-1 border-t-blue-300 bg-[#1e1e1e] text-white",
                  )}
                >
                  <Terminal size={14} aria-hidden />
                  <span className="truncate" dir="auto">
                    {title}
                  </span>
                </button>
              );
            })}
          </div>
          <button
            type="button"
            className="grid size-8 shrink-0 place-items-center rounded-lg hover:bg-white/10"
            aria-label={create}
            title={create}
            onClick={() => {
              send({ type: "create" });
            }}
          >
            <Plus size={16} />
          </button>
          <DropdownMenu defaultOpen={!current}>
            <DropdownMenuTrigger
              className="ml-auto grid size-8 shrink-0 place-items-center rounded-lg hover:bg-white/10"
              aria-label={t(($) => {
                return $.webTerminal.choose;
              })}
            >
              <ChevronDown size={16} />
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="w-64">
              {tabs.map(({ id, title, select }) => {
                return (
                  <DropdownMenuItem key={id} onClick={select}>
                    <Terminal />
                    <span className="truncate" dir="auto">
                      {title}
                    </span>
                    <span className="ml-auto font-mono text-xs text-muted-foreground">
                      {id.slice(0, 8)}
                    </span>
                    {current === id && <Check />}
                  </DropdownMenuItem>
                );
              })}
            </DropdownMenuContent>
          </DropdownMenu>
        </div>
      )}
      {!embedded && !current && ids.length === 1 && (
        <Button
          variant="outline"
          size="sm"
          className="m-2 self-start"
          onClick={tabs[0]?.select}
        >
          {tabs[0]?.title}
        </Button>
      )}
      {current && (
        <TerminalSessionBar signals={signals} id={current} control={control} />
      )}
    </>
  );
}

function TerminalSessionBar({
  signals,
  id,
  control,
}: {
  readonly signals: TerminalSignals;
  readonly id: string;
  readonly control: boolean;
}) {
  const { t } = useTranslation();
  const send = useSet(signals.terminalAction$);
  const take = () => {
    send({ type: "take", id });
  };
  const takeLabel = t(($) => {
    return $.webTerminal.take;
  });
  const create = t(($) => {
    return $.webTerminal.create;
  });
  return (
    <RemoteSessionBar
      session="terminal"
      controlling={control}
      menu={
        <>
          {!control && (
            <DropdownMenuItem onClick={take}>
              <SquareTerminal />
              {takeLabel}
            </DropdownMenuItem>
          )}
          <DropdownMenuItem
            onClick={() => {
              send({ type: "create" });
            }}
          >
            <Plus />
            {create}
          </DropdownMenuItem>
        </>
      }
    >
      {!control && (
        <Button size="sm" variant="outline" onClick={take}>
          {takeLabel}
        </Button>
      )}
    </RemoteSessionBar>
  );
}

function TerminalHeader({
  connectionId,
  name,
  signals,
  onClose,
  popout,
}: TerminalProps) {
  const { t } = useTranslation();
  const view = useGet(signals.terminalView$);
  const { id, phase } = view;
  const online = phase === "ready" || phase === "unavailable";
  const send = useSet(signals.terminalAction$);
  const create = t(($) => {
    return $.webTerminal.create;
  });
  return (
    <header className="flex min-h-14 shrink-0 items-center gap-1 border-b border-border/60 px-3">
      <SquareTerminal
        size={16}
        aria-hidden
        className="shrink-0 text-muted-foreground"
      />
      <span
        title={name}
        className="min-w-0 flex-1 truncate px-1 text-sm font-medium"
      >
        {name}
      </span>
      {online && (
        <>
          <TerminalStats signals={signals} connectionId={connectionId} />
          {id ? (
            <DropdownMenu>
              <DropdownMenuTrigger
                aria-label={t(($) => {
                  return $.webTerminal.options;
                })}
                className={buttonVariants({
                  variant: "quiet",
                  size: "icon-sm",
                })}
              >
                <Ellipsis size={16} />
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                <DropdownMenuItem
                  onClick={() => {
                    send({ type: "create" });
                  }}
                >
                  <Plus />
                  {create}
                </DropdownMenuItem>
                <DropdownMenuSeparator />
                <DropdownMenuItem
                  className="text-destructive"
                  onClick={() => {
                    send({ type: "end", id });
                  }}
                >
                  {t(($) => {
                    return $.webTerminal.end;
                  })}
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          ) : (
            view.ids.length === 0 && (
              <Button
                size="sm"
                variant="outline"
                onClick={() => {
                  send({ type: "create" });
                }}
              >
                {create}
              </Button>
            )
          )}
        </>
      )}
      <RemotePanelActions
        href={
          popout
            ? "/connectors?scope=remote-control&terminal=" +
              encodeURIComponent(connectionId) +
              (id ? "&session=" + encodeURIComponent(id) : "")
            : undefined
        }
        onClose={onClose}
      />
    </header>
  );
}
export function RemoteTerminal(props: TerminalProps) {
  const { connectionId, signals } = props;
  const { t } = useTranslation();
  const mount = useSet(signals.mountTerminal$);
  const view = useGet(signals.terminalView$);
  const generation = useGet(signals.terminalAttempt$);

  const reconnect = useSet(signals.reconnectTerminal$);
  const { phase, id } = view;
  const online = phase === "ready" || phase === "unavailable";
  return (
    <section
      aria-label={t(($) => {
        return $.webTerminal.title;
      })}
      className="@container flex h-full min-h-0 min-w-0 flex-1 flex-col bg-background"
    >
      {!props.embedded && <TerminalHeader {...props} />}
      {phase !== "ready" && (
        <div role="status" className="flex items-center gap-2 p-3 text-sm">
          {phase === "connecting" &&
            t(($) => {
              return $.webTerminal.connecting;
            })}
          {phase === "disconnected" &&
            t(($) => {
              return $.webTerminal.disconnected;
            })}
          {phase === "denied" &&
            t(($) => {
              return $.webTerminal.denied;
            })}
          {phase === "unavailable" &&
            t(($) => {
              return $.webTerminal.unavailable;
            })}
          {!online && phase !== "connecting" && (
            <Button
              size="sm"
              onClick={() => {
                reconnect();
              }}
            >
              {t(($) => {
                return $.webTerminal.retry;
              })}
            </Button>
          )}
        </div>
      )}
      {online && <Sessions signals={signals} embedded={props.embedded} />}
      <div className="min-h-0 flex-1 overflow-auto bg-[#1e1e1e] p-2">
        <div
          key={generation}
          ref={mount}
          data-connection-id={connectionId}
          data-cwd={props.cwd}
          data-embedded={props.embedded || undefined}
          data-resume={phase === "disconnected" ? id : undefined}
          className={cn(
            "relative h-full w-full caret-transparent outline-none",
            !id && "invisible",
          )}
        />
      </div>
    </section>
  );
}
