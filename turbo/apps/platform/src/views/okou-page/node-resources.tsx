import { Meter } from "@base-ui/react/meter";
import { Popover, PopoverContent, PopoverTrigger, Skeleton } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  Cpu,
  HardDrive,
  type LucideIcon,
  MemoryStick,
  Network,
} from "lucide-react";
import type { ReactNode } from "react";
import { mobileChatViewport$ } from "../../signals/okou-page/pwa-navigation.ts";
import { useTranslation } from "react-i18next";
import {
  type ResourceSample,
  mountResources$,
  usedPercent,
  nodeResources$,
} from "../../signals/node-resources.ts";
import { RateChart } from "./rate-chart.tsx";

function size(bytes: number) {
  const unit =
    bytes >= 2 ** 30 ? 3 : bytes >= 2 ** 20 ? 2 : bytes >= 1024 ? 1 : 0;
  return `${Number((bytes / 1024 ** unit).toFixed(1))} ${["B", "KiB", "MiB", "GiB"][unit]}`;
}

export function transferRate(bytes: number) {
  return `${size(bytes)}/s`;
}

function capacity(available: number, total: number) {
  return {
    value: usedPercent(available, total),
    detail: `${size(Math.max(0, total - available))} / ${size(total)}`,
  };
}

function UsageMeter({
  color,
  icon: Icon,
  label,
  value,
  detail,
}: {
  readonly color: string;
  readonly icon: LucideIcon;
  readonly label: string;
  readonly value: number;
  readonly detail: string;
}) {
  return (
    <Meter.Root
      value={value}
      className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-3 gap-y-2 @sm:grid-cols-[auto_minmax(0,1fr)_auto]"
    >
      <Meter.Label className="flex items-center gap-1.5 text-[13px] font-medium">
        <Icon size={16} aria-hidden className="text-muted-foreground" />
        {label}
      </Meter.Label>
      <span className="col-span-full row-start-3 text-muted-foreground @sm:col-span-1 @sm:row-start-auto @sm:text-right">
        {detail}
      </span>
      <Meter.Value className="min-w-9 text-right text-[13px] font-medium" />
      <Meter.Track className="col-span-full h-1.5 overflow-hidden rounded-full bg-muted-foreground/15">
        <Meter.Indicator className={`rounded-full ${color}`} />
      </Meter.Track>
    </Meter.Root>
  );
}

export function ResourceDetails({
  sidebar = false,
  data,
  name,
}: {
  readonly sidebar?: boolean;
  readonly data: ResourceSample;
  readonly name: string;
}) {
  const { t } = useTranslation();
  const system = [data.os, data.host === name ? null : data.host]
    .filter(Boolean)
    .join(" · ");
  const { transport, country, colo } = data.link;
  const browser = t(($) => {
    return $.remoteDevices.usage.browser;
  });
  // Both location codes describe the Node side of the relay.
  const route =
    transport === "Relay" ? [colo, country].filter(Boolean) : [transport];
  return (
    <>
      <p className="truncate text-muted-foreground" title={system}>
        {system}
      </p>
      <div className="grid gap-5 rounded-xl border border-divider p-4 @sm:p-5">
        <UsageMeter
          icon={Cpu}
          color="bg-emerald-500"
          label={t(($) => {
            return $.remoteDevices.usage.cpuLabel;
          })}
          value={100 - data.cpuIdle}
          detail={`${data.cores} × CPU · ${t(($) => {
            return $.remoteDevices.usage.load;
          })} ${data.load.toFixed(1)}`}
        />
        {data.memoryTotal > 0 && (
          <UsageMeter
            icon={MemoryStick}
            color="bg-blue-500"
            label={t(($) => {
              return $.remoteDevices.usage.memoryUsed;
            })}
            {...capacity(data.memoryAvailable, data.memoryTotal)}
          />
        )}
        {data.diskAvailable !== null &&
          data.diskTotal !== null &&
          data.diskTotal > 0 && (
            <UsageMeter
              icon={HardDrive}
              color="bg-slate-400"
              label={t(($) => {
                return $.remoteDevices.usage.diskUsed;
              })}
              {...capacity(data.diskAvailable, data.diskTotal)}
            />
          )}
      </div>
      <div className="grid gap-4 rounded-xl border border-divider p-4 @sm:p-5 @2xl:grid-cols-2">
        <h4 className="col-span-full flex items-center gap-1.5 text-[13px] font-medium">
          <Network size={16} aria-hidden className="text-muted-foreground" />
          {t(($) => {
            return $.remoteDevices.usage.network;
          })}
        </h4>
        <div className="col-span-full flex items-center gap-2">
          {[browser, ...route, "Node"].map((hop) => {
            return (
              <span
                key={hop}
                className="flex flex-1 items-center gap-2 after:flex-1 after:border-t-2 after:border-dotted after:border-muted-foreground/50 last:flex-none last:after:hidden"
              >
                {hop}
              </span>
            );
          })}
        </div>
        <RateChart
          showScale={!sidebar}
          compact
          color="text-emerald-600 dark:text-emerald-400"
          label={t(($) => {
            return $.remoteDevices.usage.upload;
          })}
          points={data.traffic.map((point) => {
            return point.tx;
          })}
          formatRate={transferRate}
        />
        <RateChart
          showScale={!sidebar}
          compact
          color="text-sky-600 dark:text-sky-400"
          label={t(($) => {
            return $.remoteDevices.usage.download;
          })}
          points={data.traffic.map((point) => {
            return point.rx;
          })}
          formatRate={transferRate}
        />
      </div>
    </>
  );
}

export function ResourcePreview({
  id,
  name,
  children,
}: {
  readonly children: ReactNode;
  readonly id: string;
  readonly name: string;
}) {
  const { t } = useTranslation();
  const mobile = useGet(mobileChatViewport$);
  const label = t(($) => {
    return $.remoteDevices.serviceLabels.resources;
  });
  return (
    <Popover>
      <PopoverTrigger className="-mx-1 -my-1 inline-flex flex-wrap items-center gap-x-2 gap-y-1 rounded-md p-1 tabular-nums hover:bg-state-hover hover:text-foreground focus-visible:bg-state-hover aria-expanded:bg-state-hover aria-expanded:text-foreground">
        <span className="sr-only">
          {name} · {label}
        </span>
        {children ?? label}
      </PopoverTrigger>
      <PopoverContent
        aria-label={`${name} · ${label}`}
        align="start"
        side={mobile ? "bottom" : "right"}
        sideOffset={8}
        className="max-h-[var(--available-height)] w-72 max-w-[var(--available-width)] overflow-y-auto p-4"
      >
        <NodeResources id={id} name={name} />
      </PopoverContent>
    </Popover>
  );
}

function NodeResources({
  id,
  name,
}: {
  readonly id: string;
  readonly name: string;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountResources$);
  const current = useGet(nodeResources$);
  const data = current?.id === id ? current.sample : undefined;
  return (
    <section
      ref={mount}
      data-connection-id={id}
      className="@container grid grid-cols-1 gap-3 text-xs tabular-nums"
    >
      <h3 className="break-words text-sm font-medium">{name}</h3>
      {data === undefined ? (
        <Skeleton className="h-24" />
      ) : data === null ? (
        <p role="status">
          {t(($) => {
            return $.remoteDevices.usage.unavailable;
          })}
        </p>
      ) : (
        <ResourceDetails data={data} name={name} />
      )}
    </section>
  );
}
