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
  mountResourceSummary$,
  resourceSummaries$,
  nodeResources$,
} from "../../signals/node-resources.ts";
import { RateChart } from "./rate-chart.tsx";

function size(bytes: number) {
  const unit =
    bytes >= 2 ** 30 ? 3 : bytes >= 2 ** 20 ? 2 : bytes >= 1024 ? 1 : 0;
  return `${Number((bytes / 1024 ** unit).toFixed(1))} ${["B", "KiB", "MiB", "GiB"][unit]}`;
}

function transferRate(bytes: number) {
  return `${size(bytes)}/s`;
}

function usedPercent(available: number, total: number) {
  return Math.round(100 * (Math.max(0, total - available) / total));
}

function capacity(available: number, total: number) {
  return {
    value: usedPercent(available, total),
    detail: `${size(Math.max(0, total - available))} / ${size(total)}`,
  };
}

function UsageMeter({
  icon: Icon,
  label,
  value,
  detail,
}: {
  readonly icon: LucideIcon;
  readonly label: string;
  readonly value: number;
  readonly detail: string;
}) {
  return (
    <div className="grid gap-0.5">
      <Meter.Root
        value={value}
        className="grid grid-cols-[1fr_auto] items-center gap-x-2.5 gap-y-1 text-[13px] font-medium"
      >
        <Meter.Label className="col-span-2 flex items-center gap-1.5">
          <Icon size={16} aria-hidden className="text-muted-foreground" />
          {label}
        </Meter.Label>
        <Meter.Track className="h-1.25 overflow-hidden rounded-full bg-muted-foreground/20">
          <Meter.Indicator className="rounded-full bg-emerald-500" />
        </Meter.Track>
        <Meter.Value className="min-w-8 text-right" />
      </Meter.Root>
      <span className="text-muted-foreground">{detail}</span>
    </div>
  );
}

function ResourceDetails({ data }: { readonly data: ResourceSample }) {
  const { t } = useTranslation();
  const system = [data.os, data.host].filter(Boolean).join(" · ");
  const { transport, country, colo } = data.link;
  const route =
    transport === "Relay" ? [country, colo].filter(Boolean) : [transport];
  return (
    <>
      <p className="-mt-2 truncate text-muted-foreground" title={system}>
        {system}
      </p>
      <div className="grid gap-3.5 border-y border-border py-3.5">
        <UsageMeter
          icon={Cpu}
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
              label={t(($) => {
                return $.remoteDevices.usage.diskUsed;
              })}
              {...capacity(data.diskAvailable, data.diskTotal)}
            />
          )}
      </div>
      <div className="grid gap-2">
        <h4 className="flex items-center gap-1.5 text-[13px] font-medium">
          <Network size={16} aria-hidden className="text-muted-foreground" />
          {t(($) => {
            return $.remoteDevices.usage.network;
          })}
        </h4>
        <div className="flex items-center gap-2">
          {["Node", ...route, "Okou"].map((hop) => {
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
  online,
  children,
}: {
  readonly children: ReactNode;
  readonly id: string;
  readonly name: string;
  readonly online: boolean;
}) {
  const { t } = useTranslation();
  const mobile = useGet(mobileChatViewport$);
  const mount = useSet(mountResourceSummary$);
  const data = useGet(resourceSummaries$).get(id);
  const label = t(($) => {
    return $.remoteDevices.serviceLabels.resources;
  });
  return (
    <Popover>
      <PopoverTrigger
        ref={online ? mount : undefined}
        data-connection-id={id}
        title={
          data === null
            ? t(($) => {
                return $.remoteDevices.usage.unavailable;
              })
            : undefined
        }
        openOnHover
        delay={0}
        className="-mx-1 -my-1 inline-flex flex-wrap items-center gap-x-2 gap-y-1 rounded-md p-1 tabular-nums hover:bg-state-hover hover:text-foreground focus-visible:bg-state-hover aria-expanded:bg-state-hover aria-expanded:text-foreground"
      >
        <span className="sr-only">
          {name} · {label}
        </span>
        {online ? (
          <>
            <span className="inline-flex items-center gap-1">
              <Cpu size={14} aria-hidden />
              <span className="sr-only">
                {t(($) => {
                  return $.remoteDevices.usage.cpuUsage;
                })}
              </span>
              {data ? `${100 - data.cpuIdle}%` : "—"}
            </span>
            <span className="inline-flex items-center gap-1">
              <MemoryStick size={14} aria-hidden />
              <span className="sr-only">
                {t(($) => {
                  return $.remoteDevices.usage.memoryUsage;
                })}
              </span>
              {data && data.memoryTotal > 0
                ? `${usedPercent(data.memoryAvailable, data.memoryTotal)}%`
                : "—"}
            </span>
            {children}
          </>
        ) : (
          label
        )}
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
        <ResourceDetails data={data} />
      )}
    </section>
  );
}
