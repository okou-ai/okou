import { Meter } from "@base-ui/react/meter";
import { Card } from "@okouai/ui";

import {
  Cpu,
  HardDrive,
  type LucideIcon,
  MemoryStick,
  Network,
} from "lucide-react";

import { useTranslation } from "react-i18next";
import {
  type ResourceSample,
  usedPercent,
} from "../../signals/node-resources.ts";
import { NetworkRoute } from "./network-route.tsx";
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
  data,
  name,
}: {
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
      <Card className="grid gap-5 p-4 @sm:p-5">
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
      </Card>
      <Card className="grid gap-4 p-4 @sm:p-5 @2xl:grid-cols-2">
        <h4 className="col-span-full flex items-center gap-1.5 text-[13px] font-medium">
          <Network size={16} aria-hidden className="text-muted-foreground" />
          {t(($) => {
            return $.remoteDevices.usage.network;
          })}
        </h4>
        <NetworkRoute network={data.network} />
        <RateChart
          showScale={false}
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
          showScale={false}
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
      </Card>
    </>
  );
}
