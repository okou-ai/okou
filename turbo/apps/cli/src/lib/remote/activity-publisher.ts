import type { ActivityCursor } from "@okouai/api-contracts/validators/run-diagnostics";
import { readComputers } from "./run-computers";
import type { ContextSource } from "./agent-context";
import {
  refreshSandboxActivity,
  saveSandboxActivity,
} from "../api/domains/node-tunnel";

type Viewer = (panel: ActivityCursor["panel"]) => void;

// One producer per Run. Keep only the last bounded snapshot across reconnects.
// A slow request skips ticks and cannot publish into a later subscription.
export function createActivityPublisher(
  runId: string,
  source: ContextSource | undefined,
) {
  let cursor: ActivityCursor | undefined;
  const viewers = new Set<Viewer>();
  let stop: (() => void) | undefined;
  const panel: ActivityCursor["panel"] = {
    tasks: [],
    connectors: [],
    connections: [],
  };
  let last = JSON.stringify({ panel });
  function publish() {
    for (const viewer of viewers) viewer(panel);
  }
  async function observe(connectors: string[]) {
    if (!viewers.size) return;
    const connections = await readComputers(runId);
    if (!viewers.size) return;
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
  // Only a subscribed poll may persist activity. Progress events and resource
  // discovery can arrive much faster than the panel refreshes.
  async function poll(signal: AbortSignal) {
    // A native plan needs neither a Runner read nor inference. Sample again
    // after a slow refresh, since a native plan can arrive in the meantime.
    const current = source?.progress()?.plan?.steps.length
      ? null
      : await refreshSandboxActivity(
          cursor,
          AbortSignal.any([signal, AbortSignal.timeout(12_000)]),
        );
    if (signal.aborted) return;
    const progress = source?.progress();
    if (progress?.plan?.steps.length) {
      if (cursor) {
        cursor = undefined;
        panel.tasks = [];
        publish();
      }
    } else {
      if (current) {
        cursor = current;
        panel.tasks = current.panel.tasks;
      }
      if (cursor) publish();
    }
    if (process.env.OKOU_RUN_ACTIVITY !== "1") return;
    const body = {
      panel: { ...panel },
      plan: progress?.plan?.steps.length ? progress.plan : undefined,
      subagents: progress?.subagents.length ? progress.subagents : undefined,
    };
    const key = JSON.stringify(body);
    if (key === last) return;
    last = key;
    await saveSandboxActivity(
      body,
      AbortSignal.any([signal, AbortSignal.timeout(3000)]),
    );
  }
  function start() {
    const controller = new AbortController();
    const signal = controller.signal;
    let pending = false;
    function tick() {
      if (pending || signal.aborted) return;
      pending = true;
      void poll(signal)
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
