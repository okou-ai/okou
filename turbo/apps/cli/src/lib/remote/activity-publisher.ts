import type { ActivityCursor } from "@okouai/api-contracts/validators/run-diagnostics";
import { readComputers } from "./run-computers";
import { refreshSandboxActivity } from "../api/domains/node-tunnel";

type Viewer = (panel: ActivityCursor["panel"]) => void;

// One producer per Run. Keep only the last bounded snapshot across reconnects.
// A slow request skips ticks and cannot publish into a later subscription.
export function createActivityPublisher(runId: string, hasPlan: () => boolean) {
  let cursor: ActivityCursor | undefined;
  const viewers = new Set<Viewer>();
  let stop: (() => void) | undefined;
  const panel: ActivityCursor["panel"] = {
    tasks: [],
    connectors: [],
    connections: [],
  };
  function publish() {
    for (const viewer of viewers) viewer(panel);
  }
  async function observe(connectors: string[]) {
    if (!viewers.size) return;
    const connections = await readComputers(runId);
    const size = panel.connectors.length + panel.connections.length;
    panel.connectors = [...new Set([...panel.connectors, ...connectors])].slice(
      0,
      32,
    );
    panel.connections = [
      ...new Set([...panel.connections, ...connections]),
    ].slice(0, 16);
    if (size !== panel.connectors.length + panel.connections.length) publish();
  }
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
          if (current) {
            cursor = current;
            panel.tasks = current.panel.tasks;
          }
          if (cursor) publish();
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
  function subscribe(signal: AbortSignal, viewer: Viewer) {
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
    if (cursor || panel.connectors.length || panel.connections.length)
      viewer(panel);
    stop ??= start();
  }
  return { subscribe, observe };
}
