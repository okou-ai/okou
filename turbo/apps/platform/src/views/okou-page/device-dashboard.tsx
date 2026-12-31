import { Meter } from "@base-ui/react/meter";
import { Skeleton, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { ArrowDown, ArrowUp, ChevronDown, Expand } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { nodePanel } from "../../signals/remote-node.ts";
import {
  usedPercent,
  type ResourceSample,
} from "../../signals/node-resources.ts";
import { ResourceDetails, transferRate } from "./node-resources.tsx";

const previewHeight = "h-32 @md:h-40 @xl:h-44";
export function DashboardSkeleton() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.remoteDevices.dashboard;
      })}
      className="min-h-0 flex-1 overflow-hidden"
    >
      <div className="flex h-12 items-center gap-3 border-b border-divider px-4">
        <Skeleton className="size-4" />
        <Skeleton className="h-3 w-20" />
        <Skeleton className="h-3 w-20" />
        <Skeleton className="ms-auto h-4 w-20" />
      </div>
      <div className="grid gap-5 px-4 @lg:px-6">
        <UsageSkeleton />
        <div className={cn("grid grid-cols-2 gap-3", previewHeight)}>
          <Skeleton className="rounded-2xl" />
          <Skeleton className="rounded-2xl" />
        </div>
        <div>
          <div className="flex h-8 items-center">
            <Skeleton className="h-3 w-24" />
            <Skeleton className="ms-auto h-3 w-12" />
          </div>
          {[1, 2, 3].map((row) => {
            return (
              <div key={row} className="flex h-14 items-center gap-3">
                <Skeleton className="size-5 rounded-full" />
                <div className="flex flex-col gap-2">
                  <Skeleton className="h-3 w-24" />
                  <Skeleton className="h-2 w-32" />
                </div>
                <Skeleton className="ms-auto h-2 w-12" />
              </div>
            );
          })}
          <Skeleton className="mt-2 h-3 w-28" />
        </div>
      </div>
    </div>
  );
}

function UsageSkeleton() {
  return (
    <div className="h-22 pt-3">
      <div className="flex h-8 items-center gap-4">
        <Skeleton className="h-3 w-24" />
        <Skeleton className="h-3 w-20" />
        <Skeleton className="ms-auto h-3 w-24" />
      </div>
      <div className="mt-2 grid grid-cols-3 gap-3">
        {[1, 2, 3].map((n) => {
          return (
            <div key={n} className="grid gap-3">
              <Skeleton className="h-3 w-2/3" />
              <Skeleton className="h-1.5" />
            </div>
          );
        })}
      </div>
    </div>
  );
}
function Meters({ data }: { readonly data: ResourceSample }) {
  const { t } = useTranslation();
  const values = [
    {
      label: t(($) => {
        return $.remoteDevices.usage.cpuLabel;
      }),
      value: 100 - data.cpuIdle,
      color: "bg-emerald-500",
    },
    {
      label: t(($) => {
        return $.remoteDevices.memory;
      }),
      value:
        data.memoryTotal > 0
          ? usedPercent(data.memoryAvailable, data.memoryTotal)
          : null,
      color: "bg-blue-500",
    },
    {
      label: t(($) => {
        return $.remoteDevices.disk;
      }),
      value:
        data.diskAvailable !== null && data.diskTotal
          ? usedPercent(data.diskAvailable, data.diskTotal)
          : null,
      color: "bg-slate-400",
    },
  ];
  return (
    <div className="mt-2 grid grid-cols-3 gap-3 @md:gap-5">
      {values.map(({ label, value, color }) => {
        return (
          <Meter.Root
            key={label}
            value={value ?? 0}
            className="grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-x-1 gap-y-2"
          >
            <Meter.Label className="truncate">{label}</Meter.Label>
            {value === null ? (
              <span>—</span>
            ) : (
              <Meter.Value className="font-medium" />
            )}
            <Meter.Track className="col-span-full h-1.5 overflow-hidden rounded-full bg-muted-foreground/15">
              <Meter.Indicator className={cn("rounded-full", color)} />
            </Meter.Track>
          </Meter.Root>
        );
      })}
    </div>
  );
}
export function SystemUsage({
  name,
  supported,
}: {
  readonly name: string;
  readonly supported: boolean;
}) {
  const { t } = useTranslation();
  const data = useGet(nodePanel.dashboard.sample$);
  const expanded = useGet(nodePanel.expandedUsage$);
  const toggle = useSet(nodePanel.toggleUsage$);
  const { latency } = useGet(nodePanel.terminal.terminalView$);
  if (!data) {
    return data === undefined && supported ? (
      <UsageSkeleton />
    ) : (
      <div className="flex h-22 items-center text-sm text-muted-foreground">
        {t(($) => {
          return $.remoteDevices.usage.unavailable;
        })}
      </div>
    );
  }
  const rtt = data.network?.rttMs ?? latency;
  return (
    <div className="pt-3 text-xs tabular-nums">
      <button
        type="button"
        aria-expanded={expanded}
        onClick={toggle}
        className="group flex h-8 w-full cursor-pointer items-center gap-2 rounded-lg hover:bg-muted @max-md:gap-1 @lg:gap-4"
      >
        <span className="flex min-w-0 items-center gap-1 font-semibold @md:text-sm">
          <span className="truncate">
            {t(($) => {
              return $.remoteDevices.systemUsage;
            })}
          </span>
          <ChevronDown className="size-3.5 shrink-0 group-aria-expanded:rotate-180" />
        </span>
        <span className="flex min-w-0 flex-1 items-center gap-1 text-muted-foreground @max-md:text-[11px]">
          <span
            className="truncate"
            title={[data.os, data.host === name ? null : data.host]
              .filter(Boolean)
              .join(" · ")}
          >
            {data.stale
              ? t(($) => {
                  return $.remoteDevices.staleUsage;
                })
              : data.os}
          </span>
          {rtt !== undefined && (
            <span className="shrink-0">
              ·{" "}
              {t(
                ($) => {
                  return $.remoteDevices.latencyMs;
                },
                { ms: Math.round(rtt) },
              )}
            </span>
          )}
        </span>
        {!expanded && (
          <span className="ms-auto flex shrink-0 items-center gap-1 whitespace-nowrap text-muted-foreground @max-md:gap-0.5 @max-md:text-[11px] @md:gap-2">
            <ArrowDown className="size-3 text-sky-600" />
            {transferRate(data.rx)}
            <ArrowUp className="size-3 text-emerald-600" />
            {transferRate(data.tx)}
          </span>
        )}
      </button>
      {expanded ? (
        <div className="mt-2 grid gap-3 text-sm">
          <ResourceDetails data={data} />
        </div>
      ) : (
        <div className="h-11 overflow-hidden">
          <Meters data={data} />
        </div>
      )}
    </div>
  );
}

export function SessionSurface({
  kind,
  visible,
  preview,
  children,
}: {
  readonly kind: "terminal" | "desktop";
  readonly visible: boolean;
  readonly preview: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);
  const terminal = useGet(nodePanel.terminal.terminalView$);
  return (
    <div
      hidden={!visible}
      className={cn(
        "relative min-h-0 min-w-0 overflow-hidden",
        preview ? "rounded-2xl" : "flex-1",
      )}
    >
      <div
        inert={preview}
        className={cn(
          "flex size-full flex-col",
          preview &&
            kind === "terminal" &&
            "[&_canvas]:size-full! [&_canvas]:object-contain",
        )}
      >
        {children}
      </div>
      {preview && (
        <button
          type="button"
          aria-label={t(($) => {
            return kind === "desktop"
              ? $.remoteDesktop.title
              : $.webTerminal.title;
          })}
          className="absolute inset-0 grid place-items-center rounded-2xl bg-overlay/30 text-on-filled opacity-0 transition-opacity hover:opacity-100 focus-visible:opacity-100"
          onClick={() => {
            return select(kind, kind === "terminal" ? terminal.id : undefined);
          }}
        >
          <Expand aria-hidden size={20} />
        </button>
      )}
    </div>
  );
}

export { previewHeight };
