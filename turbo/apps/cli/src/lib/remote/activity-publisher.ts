import {
  runnerActivityEntriesSchema,
  type RunActivity,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { constants } from "node:fs";
import { open } from "node:fs/promises";
import { object, string } from "zod";
import { readComputers } from "./run-computers";
import type { ContextSource } from "./agent-context";
import { updateRunActivity } from "../api/domains/node-tunnel";

const snapshot = object({
  revision: string().min(1).max(128),
  entries: runnerActivityEntriesSchema,
});

// Guest replaces this private file atomically. Use the same 16 KiB evidence
// limit and envelope allowance as the completion path.
async function readSnapshot(path: string) {
  const file = await open(
    path,
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  ).catch((error: NodeJS.ErrnoException) => {
    // There may be no public events yet when the first viewer subscribes.
    if (error.code !== "ENOENT") throw error;
    return undefined;
  });
  if (!file) return;
  try {
    const info = await file.stat();
    if (!info.isFile() || info.size > 17 * 1024) return;
    const data = Buffer.alloc(info.size);
    const { bytesRead } = await file.read(data, 0, data.length, 0);
    if (bytesRead === data.length)
      return snapshot.parse(JSON.parse(data.toString("utf8")));
  } finally {
    await file.close();
  }
}

type Resources = Omit<RunActivity["panel"], "tasks">;
type Viewer = (panel: Resources) => void;

// One producer per Run. Keep only the last bounded snapshot across reconnects.
// A slow request skips ticks and cannot publish into a later subscription.
export function createActivityPublisher(
  runId: string,
  source: ContextSource | undefined,
) {
  let revision: string | undefined;
  const viewers = new Set<Viewer>();
  let stop: (() => void) | undefined;
  // Keep prior model output only as a hint for the next inference.
  let previousTasks: RunActivity["panel"]["tasks"] = [];
  const panel: Resources = {
    connectors: [],
    connections: [],
  };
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
  async function poll(signal: AbortSignal) {
    const path = process.env.OKOU_ACTIVITY_SNAPSHOT;
    if (!path || process.env.OKOU_RUN_ACTIVITY !== "1") return;
    const current = await readSnapshot(path);
    if (
      signal.aborted ||
      !current?.entries.length ||
      current.revision === revision
    )
      return;
    const activity = await updateRunActivity(
      {
        runId,
        entries: current.entries,
        provisionalActivity: {
          panel: { ...panel, tasks: previousTasks },
          subagents: source?.progress()?.subagents,
        },
      },
      AbortSignal.any([signal, AbortSignal.timeout(12_000)]),
    );
    if (signal.aborted) return;
    revision = current.revision;
    previousTasks = activity?.panel.tasks ?? [];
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
    if (panel.connectors.length || panel.connections.length) viewer(panel);
    stop ??= start();
  }
  return { subscribe, observe };
}
