import { revealViewTab$ } from "../../signals/view-router.ts";
import type { ReactNode } from "react";
import {
  PanelHeader,
  PanelTitle,
  Button,
  ToggleButton,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  cn,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useLastResolved, useSet } from "ccstate-react";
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
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "../../signals/remote-device-directory.ts";
import { usedPercent } from "../../signals/node-resources.ts";
import { standaloneResources } from "../../signals/terminal-stream.ts";
import { RemotePanelActions } from "./remote-desktop.tsx";
import { transferRate } from "./node-resources.tsx";

function TerminalStats({
  latency,
  resources,
}: {
  readonly latency?: number;
  readonly resources: boolean;
}) {
  const { t } = useTranslation();
  const data = useGet(standaloneResources.sample$);
  return (
    <div className="hidden shrink-0 items-center gap-3 px-1 font-mono text-xs tabular-nums text-muted-foreground @[32rem]:flex">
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
              { ms: Math.round(latency) },
            )}
      </span>
      {resources && (
        <div className="hidden items-center gap-3 @[45rem]:flex">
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
            className="hidden items-center gap-1 @[50rem]:flex @[60rem]:hidden"
            title={t(($) => {
              return $.remoteDevices.usage.network;
            })}
          >
            <ArrowDownUp size={12} />
            {data ? transferRate(data.rx + data.tx) : "—"}
          </span>
          <span
            className="hidden items-center gap-1 @[60rem]:flex"
            title={t(($) => {
              return $.remoteDevices.usage.download;
            })}
          >
            <ArrowDown size={12} />
            {data ? transferRate(data.rx) : "—"}
          </span>
          <span
            className="hidden items-center gap-1 @[60rem]:flex"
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

interface SessionTab {
  readonly id: string;
  readonly title: string;
  readonly icon: ReactNode;
  readonly detail: ReactNode;
  readonly select: () => void;
}

interface SessionHeaderProps {
  readonly connectionId: string;
  readonly icon: ReactNode;
  readonly label: string;
  readonly online: boolean;
  readonly latency?: number;
  readonly tabs: SessionTab[];
  readonly current?: string;
  readonly createLabel: string;
  readonly create?: () => void;
  readonly chooseLabel: string;
  readonly optionsLabel: string;
  readonly options: ReactNode;
  readonly onClose: () => void;
}

function SessionTabs({
  tabs,
  current,
  create,
  createLabel,
  chooseLabel,
}: SessionHeaderProps) {
  const reveal = useSet(revealViewTab$);
  return (
    <>
      <div className="flex min-w-0 items-center gap-1 overflow-x-auto [scrollbar-width:none]">
        {tabs.map(({ id, title, icon, select }) => {
          return (
            <ToggleButton
              key={id}
              title={title}
              ref={id === current ? reveal : undefined}
              selected={id === current}
              onPointerDown={(event) => {
                if (id === current && event.button === 0) {
                  event.preventDefault();
                }
              }}
              onClick={select}
              className={cn(
                "h-8 max-w-44 shrink-0 gap-2 px-3 py-0 @max-md:max-w-full @max-md:gap-1 @max-md:px-2",
                current && id !== current && "@max-md:hidden",
              )}
            >
              {icon}
              <span className="truncate" dir="auto">
                {title}
              </span>
            </ToggleButton>
          );
        })}
      </div>
      <Button
        variant="quiet"
        size="icon-sm"
        className="shrink-0"
        aria-label={createLabel}
        showTooltip
        disabled={!create}
        onClick={create}
      >
        <Plus />
      </Button>
      {tabs.length > 1 && (
        <DropdownMenu defaultOpen={!current}>
          <DropdownMenuTrigger
            className={buttonVariants({
              variant: "quiet",
              size: "icon-sm",
              className: "shrink-0",
            })}
            aria-label={chooseLabel}
          >
            <ChevronDown size={16} />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" localPortal className="w-64">
            {tabs.map(({ id, title, icon, detail, select }) => {
              return (
                <DropdownMenuItem key={id} onClick={select}>
                  {icon}
                  <span className="flex-1 truncate" dir="auto">
                    {title}
                  </span>
                  {detail}
                  {current === id && <Check />}
                </DropdownMenuItem>
              );
            })}
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </>
  );
}

export function StandaloneSessionHeader(props: SessionHeaderProps) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const { device } = terminalDevice(devices, props.connectionId);
  const name = device?.displayName ?? props.label;
  return (
    <PanelHeader className="relative z-20 gap-1 px-2 @md:px-3">
      <div
        title={name}
        className="mr-1 flex max-w-[23%] shrink-0 items-center gap-2 text-sm font-medium @md:mr-3 @sm:@max-md:[&>svg]:hidden"
      >
        {props.icon}
        <PanelTitle className="@max-sm:sr-only" dir="auto">
          {name}
        </PanelTitle>
      </div>
      <div className="flex min-w-0 flex-1 items-center gap-1">
        {props.online && <SessionTabs {...props} />}
      </div>
      {props.online && (
        <TerminalStats
          latency={props.latency}
          resources={!!device?.supportsResources}
        />
      )}
      {props.online && props.options && (
        <DropdownMenu>
          <DropdownMenuTrigger
            aria-label={props.optionsLabel}
            className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
          >
            <Ellipsis size={16} />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" localPortal>
            {props.options}
          </DropdownMenuContent>
        </DropdownMenu>
      )}
      <RemotePanelActions onClose={props.onClose} />
    </PanelHeader>
  );
}
