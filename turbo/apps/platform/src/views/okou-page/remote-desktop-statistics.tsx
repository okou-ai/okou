import {
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverTrigger,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { useGet, useSet } from "ccstate-react";
import { Activity, ArrowDown, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { DesktopSignals } from "../../signals/remote-desktop.ts";
import type { DesktopStats } from "../../signals/remote-desktop-stats.ts";

function bandwidth(rate: number | null | undefined) {
  if (rate === null || rate === undefined) {
    return "—";
  }
  if (rate > 0 && rate < 0.001) {
    return `${Math.round(rate * 1_000_000)} bps`;
  }
  if (rate > 0 && rate < 1) {
    return `${Math.round(rate * 1000)} kbps`;
  }
  return `${rate.toFixed(1)} Mbps`;
}

function total(bytes: number | undefined) {
  if (bytes === undefined) {
    return "—";
  }
  if (bytes < 10_000) {
    return `${bytes} B`;
  }
  return `${(bytes / 1_000_000).toFixed(2)} MB`;
}

function DownloadChart({
  history,
}: {
  readonly history: DesktopStats["history"];
}) {
  const last = history.at(-1);
  if (!last) {
    return null;
  }
  const peak = Math.max(
    0.001,
    ...history.map((p) => {
      return p.mbps;
    }),
  );
  const points = history.map(({ at, mbps }) => {
    return `${240 - (last.at - at) / 250},${46 - (mbps / peak) * 44}`;
  });
  return (
    <svg
      aria-hidden="true"
      viewBox="0 0 240 48"
      className="h-12 w-full text-emerald-500"
      preserveAspectRatio="none"
    >
      <polyline
        points={points.join(" ")}
        fill="none"
        stroke="currentColor"
        strokeWidth={1.5}
      />
    </svg>
  );
}

export function DesktopStatistics({
  signals,
}: {
  readonly signals: DesktopSignals;
}) {
  const { t } = useTranslation();
  const monitor = useSet(signals.monitor$);
  const host = useGet(signals.statsHost$);
  const stats = useGet(signals.stats$);
  const name = t(($) => {
    return $.remoteDesktop.stats;
  });
  const { latency, fps, download } = summary(stats);
  return (
    <div ref={monitor} className="shrink-0">
      <Popover>
        <PopoverTrigger
          aria-label={name}
          title={name}
          className="inline-flex h-8 items-center gap-1 rounded-lg px-1 whitespace-nowrap font-mono text-xs tabular-nums text-muted-foreground hover:bg-state-hover hover:text-foreground"
        >
          <Activity
            size={14}
            aria-hidden
            className="hidden text-emerald-500 @[24rem]:block"
          />
          <span className="w-14 text-right">{latency}</span>
          <span className="hidden w-16 border-l text-right @[35rem]:block">
            {fps}
          </span>
          <span className="hidden w-28 items-center justify-end gap-1 border-l @[44rem]:flex">
            <ArrowDown size={12} aria-hidden />
            {download}
          </span>
        </PopoverTrigger>
        <PopoverContent
          portalContainer={host}
          positionerClassName="z-10"
          aria-label={name}
          className="grid max-h-(--available-height) max-w-[calc(100vw-2rem)] gap-2 overflow-y-auto text-sm"
        >
          <div className="flex items-center justify-between">
            <span className="font-medium">{name}</span>
            <PopoverClose
              className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
              aria-label={t(($) => {
                return $.actions.close;
              })}
            >
              <X size={16} aria-hidden />
            </PopoverClose>
          </div>
          <DesktopMenuStats signals={signals} />
          {stats?.fps === 0 && (
            <p className="text-xs text-muted-foreground">
              {t(($) => {
                return $.remoteDesktop.idle;
              })}
            </p>
          )}
          <div className="border-y py-2 font-mono text-xs tabular-nums text-muted-foreground">
            {t(($) => {
              return $.remoteDesktop.history;
            })}
            <DownloadChart history={stats?.history ?? []} />
          </div>
          <dl className="grid grid-cols-[1fr_auto] gap-2 text-xs">
            <dt>
              {t(($) => {
                return $.remoteDesktop.received;
              })}
            </dt>
            <dd className="text-right font-mono tabular-nums">
              {total(stats?.received)}
            </dd>
            <dt>
              {t(($) => {
                return $.remoteDesktop.sent;
              })}
            </dt>
            <dd className="text-right font-mono tabular-nums">
              {total(stats?.sent)}
            </dd>
          </dl>
        </PopoverContent>
      </Popover>
    </div>
  );
}

function summary(stats: DesktopStats | null) {
  const latency =
    !stats || stats.latency === null ? "—" : `${stats.latency} ms`;
  const fps = !stats || stats.fps === null ? "—" : `${stats.fps} FPS`;
  const download = bandwidth(stats?.download);
  return { latency, fps, download };
}

export function DesktopMenuStats({
  signals,
}: {
  readonly signals: DesktopSignals;
}) {
  const { t } = useTranslation();
  const stats = useGet(signals.stats$);
  const { latency, fps, download } = summary(stats);
  const rows = [
    [
      t(($) => {
        return $.remoteDesktop.video;
      }),
      stats ? `${stats.width} × ${stats.height} · ${stats.codec}` : "—",
    ],
    [
      t(($) => {
        return $.remoteDesktop.transport;
      }),
      stats?.transport === "relay"
        ? t(($) => {
            return $.remoteDesktop.relay;
          })
        : stats
          ? `WebRTC ${stats.transport}`
          : "—",
    ],
    ...(stats?.transport === "RTP"
      ? [
          [
            t(($) => {
              return $.remoteDesktop.buffer;
            }),
            stats.bufferMs === undefined
              ? "—"
              : `${stats.bufferMs.toFixed(1)} ms`,
          ],
          [
            t(($) => {
              return $.remoteDesktop.decode;
            }),
            stats.decodeMs === undefined
              ? "—"
              : `${stats.decodeMs.toFixed(1)} ms`,
          ],
        ]
      : []),
    [
      t(($) => {
        return $.remoteDesktop.latency;
      }),
      latency,
    ],
    [
      t(($) => {
        return $.remoteDesktop.frames;
      }),
      fps,
    ],
    [
      t(($) => {
        return $.remoteDesktop.download;
      }),
      download,
    ],
    [
      t(($) => {
        return $.remoteDesktop.upload;
      }),
      bandwidth(stats?.upload),
    ],
  ];
  return (
    <dl className="grid grid-cols-[1fr_auto] gap-2 px-2 py-1.5 text-xs">
      {rows.map(([label, value]) => {
        return (
          <div className="contents" key={label}>
            <dt className="text-muted-foreground">{label}</dt>
            <dd className="text-right font-mono tabular-nums">{value}</dd>
          </div>
        );
      })}
    </dl>
  );
}
