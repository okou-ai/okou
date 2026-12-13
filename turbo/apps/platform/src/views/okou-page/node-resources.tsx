import { Skeleton, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  mountResources$,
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

export function NodeResources({ id }: { readonly id: string }) {
  const { t } = useTranslation();
  const mount = useSet(mountResources$);
  const current = useGet(nodeResources$);
  const data = current?.id === id ? current.sample : undefined;
  return (
    <section
      ref={mount}
      data-connection-id={id}
      className="@container grid gap-3 rounded-xl border border-divider bg-card p-4 text-xs tabular-nums"
    >
      <h3 className="text-sm font-medium">
        {t(($) => {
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
              used={1 - data.memoryAvailable / data.memoryTotal}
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
          <div className="flex flex-wrap justify-between gap-2 border-t border-divider pt-2">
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
      )}
    </section>
  );
}
