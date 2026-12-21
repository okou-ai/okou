import type {
  IrohSessionStats,
  NodeTunnelSession,
} from "@okouai/core/node-tunnel/session";
import { monotonicNow } from "../lib/time.ts";
import { setLoop } from "./utils.ts";

interface Traffic {
  readonly width: number;
  readonly height: number;
  readonly codec: string;
  readonly received: number;
  readonly sent: number;
}

interface Point {
  readonly at: number;
  readonly mbps: number;
}

export interface DesktopStats extends Traffic {
  readonly network: IrohSessionStats | undefined;
  readonly latency: number | null;
  readonly fps: number | null;
  readonly download: number | null;
  readonly upload: number | null;
  readonly history: readonly Point[];
}

const SAMPLE_MS = 1000;
const STALE_MS = 3 * SAMPLE_MS;

export function monitorDesktop(
  element: HTMLElement,
  session: NodeTunnelSession,
  traffic: Traffic,
  signal: AbortSignal,
  publish: (stats: DesktopStats) => void,
) {
  let baseline = monotonicNow();
  let received = traffic.received;
  let sent = traffic.sent;
  let history: Point[] = [];
  let frames = 0;

  // The renderer reports at most one presented picture per animation frame.
  element.addEventListener(
    "desktop-frame",
    () => {
      if (!document.hidden) {
        frames++;
      }
    },
    { signal },
  );

  // QUIC keeps its own RTT estimate. Sample it together with the selected
  // path so a handover never pairs the new relay with an old probe.
  function networkSample() {
    const network = document.hidden ? undefined : session.networkStats?.();
    const latency =
      network?.rttMs === undefined ? null : Math.round(network.rttMs);
    return { network, latency };
  }

  function reset() {
    baseline = monotonicNow();
    received = traffic.received;
    sent = traffic.sent;
    frames = 0;
    history = [];
    publish({
      ...traffic,
      history,
      ...networkSample(),
      fps: null,
      download: null,
      upload: null,
    });
  }
  document.addEventListener("visibilitychange", reset, { signal });
  reset();

  setLoop(
    () => {
      const at = monotonicNow();
      const elapsed = at - baseline;
      if (document.hidden || elapsed < SAMPLE_MS) {
        return false;
      }
      if (elapsed > STALE_MS) {
        reset();
        return false;
      }
      const download = ((traffic.received - received) * 8) / (elapsed * 1000);
      const upload = ((traffic.sent - sent) * 8) / (elapsed * 1000);
      const fps = Math.round((frames * 1000) / elapsed);
      history = history.filter((point) => {
        return point.at > at - 60_000;
      });
      history.push({ at, mbps: download });
      baseline = at;
      received = traffic.received;
      sent = traffic.sent;
      frames = 0;
      publish({
        ...traffic,
        history,
        ...networkSample(),
        fps,
        download,
        upload,
      });
      return false;
    },
    SAMPLE_MS,
    signal,
    { testIntervalMs: 10 },
  );
}
