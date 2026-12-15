import { Meter } from "@base-ui/react/meter";
import { Popover, PopoverContent, PopoverTrigger, Skeleton } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import {
  Cpu,
  HardDrive,
  type LucideIcon,
  MemoryStick,
  Network,
} from "lucide-react";
import type { ReactNode } from "react";
import { regionNames$ } from "../../signals/locale-formatters.ts";
import { mobileChatViewport$ } from "../../signals/okou-page/pwa-navigation.ts";
import { useTranslation } from "react-i18next";
import {
  type ResourceSample,
  mountResources$,
  usedPercent,
  nodeResources$,
  relayCity$,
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

function RelayLocation({
  link,
  city$,
}: {
  readonly link: ResourceSample["link"];
  readonly city$: typeof relayCity$;
}) {
  const { t } = useTranslation();
  const regions = useGet(regionNames$);
  const city = useLoadable(city$);
  const relay = t(($) => {
    return $.remoteDevices.usage.relay;
  });
  const unknown = t(($) => {
    return $.remoteDevices.usage.unknownLocation;
  });
  const country =
    link.country && /^[A-Z]{2}$/.test(link.country)
      ? regions.of(link.country)
      : undefined;
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={240}
        closeDelay={180}
        className="-m-1 rounded-md p-1 underline decoration-dotted decoration-muted-foreground/50 underline-offset-4 hover:bg-state-hover focus-visible:bg-state-hover aria-expanded:bg-state-hover aria-expanded:no-underline"
      >
        {relay}
      </PopoverTrigger>
      <PopoverContent
        aria-label={relay}
        side="top"
        sideOffset={8}
        className="w-fit max-w-[var(--available-width)] p-3 text-xs"
      >
        <dl className="grid grid-cols-[minmax(0,1fr)_minmax(0,auto)] gap-x-5 gap-y-2 wrap-anywhere">
          <dt className="text-muted-foreground">
            {t(($) => {
              return $.remoteDevices.usage.computerEgress;
            })}
          </dt>
          <dd className="text-right">
            {country && <span>{country} </span>}
            <span className="text-muted-foreground">
              {link.country || unknown}
            </span>
          </dd>
          <dt className="text-muted-foreground">
            {t(($) => {
              return $.remoteDevices.usage.relayNode;
            })}
          </dt>
          <dd className="text-right">
            {city.state === "hasData" && city.data && <span>{city.data} </span>}
            <span className="text-muted-foreground">
              {link.colo || unknown}
            </span>
          </dd>
        </dl>
      </PopoverContent>
    </Popover>
  );
}

export function ResourceDetails({
  city$,
  sidebar = false,
  data,
  name,
}: {
  readonly sidebar?: boolean;
  readonly city$: typeof relayCity$;
  readonly data: ResourceSample;
  readonly name: string;
}) {
  const { t } = useTranslation();
  const system = [data.os, data.host === name ? null : data.host]
    .filter(Boolean)
    .join(" · ");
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
          <span>
            {t(($) => {
              return $.remoteDevices.usage.browser;
            })}
          </span>
          <span className="flex-1 border-t-2 border-dotted border-muted-foreground/50" />
          {data.link.transport === "Relay" ? (
            <RelayLocation link={data.link} city$={city$} />
          ) : data.link.transport === "WebRTC" ? (
            <span>
              {t(($) => {
                return $.remoteDevices.usage.direct;
              })}
            </span>
          ) : (
            <span>{data.link.transport}</span>
          )}
          <span className="flex-1 border-t-2 border-dotted border-muted-foreground/50" />
          <span>
            {t(($) => {
              return $.remoteDevices.usage.computer;
            })}
          </span>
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
        <ResourceDetails city$={relayCity$} data={data} name={name} />
      )}
    </section>
  );
}
