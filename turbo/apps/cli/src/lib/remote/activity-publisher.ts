import type { ActivityCursor } from "@okouai/api-contracts/validators/run-diagnostics";
import { refreshSandboxActivity } from "../api/domains/node-tunnel";

type Viewer = (panel: ActivityCursor["panel"]) => void;

// One producer per Run. Keep only the last bounded snapshot across reconnects.
// A slow request skips ticks and cannot publish into a later subscription.
export function createActivityPublisher(hasPlan: () => boolean) {
  let cursor: ActivityCursor | undefined;
  const viewers = new Set<Viewer>();
  let stop: (() => void) | undefined;
  function start() {
    const controller = new AbortController();
    const signal = controller.signal;
    let pending = false;
    function tick() {
      if (pending || signal.aborted) return;
      pending = true;
      void refreshSandboxActivity(
        cursor,
        hasPlan(),
        AbortSignal.any([signal, AbortSignal.timeout(12_000)]),
      )
        .then((current) => {
          if (signal.aborted) return;
          if (current) cursor = current;
          if (cursor) {
            for (const viewer of viewers) viewer(cursor.panel);
          }
        })
        .catch(() => {
          // Failure of the optional summary must not close live diagnostics.
          if (!signal.aborted) console.error("Sandbox activity unavailable");
        })
        .finally(() => {
          pending = false;
        });
    }
    const timer = setInterval(tick, 5000);
    tick();
    return () => {
      clearInterval(timer);
      controller.abort();
    };
  }
  return (signal: AbortSignal, viewer: Viewer) => {
    if (signal.aborted) return;
    viewers.add(viewer);
    signal.addEventListener(
      "abort",
      () => {
        viewers.delete(viewer);
        if (!viewers.size) {
          stop?.();
          stop = undefined;
        }
      },
      { once: true },
    );
    if (cursor) viewer(cursor.panel);
    stop ??= start();
  };
}
