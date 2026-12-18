import {
  cn,
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverHeader,
  PopoverSeparator,
  PopoverTitle,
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
          className={cn(
            buttonVariants({ variant: "quiet", size: "sm" }),
            "gap-1 px-1 font-mono text-xs tabular-nums",
          )}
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
          className="grid max-h-(--available-height) max-w-[calc(100vw-2rem)] gap-2 overflow-y-auto text-sm"
        >
          <PopoverHeader className="flex-row items-center justify-between">
            <PopoverTitle>{name}</PopoverTitle>
            <PopoverClose
              className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
              aria-label={t(($) => {
                return $.actions.close;
              })}
            >
              <X size={16} aria-hidden />
            </PopoverClose>
          </PopoverHeader>
          <DesktopMenuStats signals={signals} />
          <PopoverSeparator className="m-0" />
          <div className="font-mono text-xs tabular-nums text-muted-foreground">
            {t(($) => {
              return $.remoteDesktop.history;
            })}
            <DownloadChart history={stats?.history ?? []} />
          </div>
          <PopoverSeparator className="m-0" />
          <StatList
            rows={[
              [
                t(($) => {
                  return $.remoteDesktop.received;
                }),
                total(stats?.received),
              ],
              [
                t(($) => {
                  return $.remoteDesktop.sent;
                }),
                total(stats?.sent),
              ],
            ]}
          />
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
  const network = stats?.network;
  const relay = t(($) => {
    return $.remoteDesktop.relay;
  });
  function transport() {
    if (!stats) {
      return "—";
    }
    if (stats.transport === "relay") {
      return relay;
    }
    if (stats.transport !== "iroh") {
      return `WebRTC ${stats.transport}`;
    }
    const protocol = "Tunnel v3 · iroh QUIC";
    if (network?.direct) {
      return `${protocol} · ${t(($) => {
        return $.remoteDevices.usage.direct;
      })}`;
    }
    return network?.pathRelay ? `${protocol} · ${relay}` : protocol;
  }
  const rows: StatRow[] = [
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
      transport(),
    ],
    ...(stats?.transport === "iroh"
      ? ([
          [
            t(($) => {
              return $.remoteDesktop.browserRelay;
            }),
            network?.homeRelay ?? "—",
          ],
          [
            t(($) => {
              return $.remoteDesktop.computerRelay;
            }),
            network?.computerRelay ?? "—",
          ],
          ...(!network?.direct
            ? ([
                [
                  t(($) => {
                    return $.remoteDesktop.pathRelay;
                  }),
                  network?.pathRelay ?? "—",
                ],
              ] as const)
            : []),
        ] as const)
      : []),
    ...(stats?.transport === "RTP"
      ? ([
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
        ] as const)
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
  return <StatList rows={rows} />;
}

type StatRow = readonly [label: string, value: string];

function StatList({ rows }: { readonly rows: readonly StatRow[] }) {
  return (
    <dl className="grid grid-cols-[1fr_auto] gap-2 text-xs">
      {rows.map(([label, value]) => {
        return (
          <div className="contents" key={label}>
            <dt className="text-muted-foreground">{label}</dt>
            <dd className="min-w-0 text-right font-mono wrap-anywhere tabular-nums">
              {value}
            </dd>
          </div>
        );
      })}
    </dl>
  );
}
