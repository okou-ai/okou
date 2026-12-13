import {
  Popover,
  PopoverContent,
  PopoverTrigger,
  Skeleton,
  cn,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { Cpu, MemoryStick } from "lucide-react";
import { mobileChatViewport$ } from "../../signals/okou-page/pwa-navigation.ts";
import { useTranslation } from "react-i18next";
import {
  type ResourceSample,
  mountResources$,
  mountResourceSummary$,
  resourceSummaries$,
  nodeResources$,
} from "../../signals/node-resources.ts";

function size(bytes: number) {
  const unit =
    bytes >= 2 ** 30 ? 3 : bytes >= 2 ** 20 ? 2 : bytes >= 1024 ? 1 : 0;
  return `${Number((bytes / 1024 ** unit).toFixed(1))} ${["B", "KiB", "MiB", "GiB"][unit]}`;
}

function Meter({
  label,
  value,
  detail,
  used,
}: {
  readonly label: string;
  readonly value: string;
  readonly detail: string;
  readonly used: number;
}) {
  return (
    <div className="grid min-w-0 content-start gap-1">
      <span className="text-base font-semibold">{value}</span>
      <div className="flex gap-0.5" aria-hidden>
        {Array.from({ length: 10 }, (_, i) => {
          return (
            <span
              key={i}
              className={cn(
                "h-2 flex-1 rounded-xs",
                i < Math.round(10 * used)
                  ? "bg-emerald-500"
                  : "bg-muted-foreground/20",
              )}
            />
          );
        })}
      </div>
      <span className="font-medium">{label}</span>
      <span className="break-words text-muted-foreground">{detail}</span>
    </div>
  );
}

export function ResourcePreview({
  id,
  name,
  online,
}: {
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
        className="-mx-1 -my-1 inline-flex items-center gap-3 rounded-md p-1 tabular-nums hover:bg-state-hover hover:text-foreground focus-visible:bg-state-hover aria-expanded:bg-state-hover aria-expanded:text-foreground"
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
                ? `${Math.round(100 * (1 - data.memoryAvailable / data.memoryTotal))}%`
                : "—"}
            </span>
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
        className="max-h-[var(--available-height)] w-80 max-w-[var(--available-width)] overflow-y-auto p-3"
      >
        <NodeResources id={id} name={name} />
      </PopoverContent>
    </Popover>
  );
}

export function NodeResources({
  id,
  name,
}: {
  readonly id: string;
  readonly name?: string;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountResources$);
  const current = useGet(nodeResources$);
  const data = current?.id === id ? current.sample : undefined;
  return (
    <section
      ref={mount}
      data-connection-id={id}
      className={cn(
        "@container grid gap-3 text-xs tabular-nums",
        name === undefined && "rounded-xl border border-border bg-card p-4",
      )}
    >
      <h3 className="break-words text-sm font-medium">
        {name ??
          t(($) => {
            return $.remoteDevices.serviceLabels.resources;
          })}
      </h3>
      {data === undefined ? (
        <Skeleton className="h-24" />
      ) : data === null ? (
        <p role="status">
          {t(($) => {
            return $.remoteDevices.usage.unavailable;
          })}
        </p>
      ) : (
        <>
          <p className="break-words text-muted-foreground">
            {[data.os, data.host].filter(Boolean).join(" · ")}
          </p>
          <div className="grid grid-cols-2 gap-3 @md:grid-cols-4">
            <Meter
              label={t(($) => {
                return $.remoteDevices.usage.cpu;
              })}
              value={`${data.cpuIdle}%`}
              used={1 - data.cpuIdle / 100}
              detail={`${data.cores} × CPU · ${t(($) => {
                return $.remoteDevices.usage.load;
              })} ${data.load.toFixed(1)}`}
            />
            <Meter
              label={t(($) => {
                return $.remoteDevices.usage.memory;
              })}
              value={size(data.memoryAvailable)}
              used={
                data.memoryTotal > 0
                  ? 1 - data.memoryAvailable / data.memoryTotal
                  : 0
              }
              detail={`/ ${size(data.memoryTotal)}`}
            />
            {data.diskAvailable !== null &&
              data.diskTotal !== null &&
              data.diskTotal > 0 && (
                <Meter
                  label={t(($) => {
                    return $.remoteDevices.usage.disk;
                  })}
                  value={size(data.diskAvailable)}
                  used={1 - data.diskAvailable / data.diskTotal}
                  detail={`/ ${size(data.diskTotal)}`}
                />
              )}
            {data.gpu && (
              <Meter
                label={t(($) => {
                  return $.remoteDevices.usage.gpu;
                })}
                value={`${data.gpu.idle}%`}
                used={1 - data.gpu.idle / 100}
                detail={data.gpu.name}
              />
            )}
          </div>
          <ResourceConnection data={data} />
        </>
      )}
    </section>
  );
}

function ResourceConnection({ data }: { readonly data: ResourceSample }) {
  const { t } = useTranslation();
  return (
    <>
      <div className="flex flex-wrap justify-between gap-2 border-t border-border pt-2">
        <span>
          {[data.link.transport, data.link.colo, data.link.country]
            .filter(Boolean)
            .join(" · ")}
        </span>
        {data.latency !== null && (
          <span>
            {t(($) => {
              return $.remoteDesktop.latency;
            })}{" "}
            {t(
              ($) => {
                return $.remoteDevices.latencyMs;
              },
              { ms: data.latency },
            )}
          </span>
        )}
        <span>
          {t(
            ($) => {
              return $.remoteDevices.usage.traffic;
            },
            { up: size(data.tx), down: size(data.rx) },
          )}
        </span>
      </div>
      <div className="flex flex-wrap gap-3">
        <span className="text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.usage.node;
          })}
        </span>
        {data.nodeCpu !== null && (
          <span>
            {t(
              ($) => {
                return $.remoteDevices.usage.processCpu;
              },
              { percent: data.nodeCpu },
            )}
          </span>
        )}
        {data.nodeMemory !== null && <span>{size(data.nodeMemory)}</span>}
      </div>
    </>
  );
}
