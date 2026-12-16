import {
  LIVE_PROGRESS_REQUEST,
  RUN_ACTIVITY_REQUEST,
} from "@okouai/core/node-tunnel/agent-context";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "./external/feature-switch.ts";
import {
  liveRunDiagnosticsSchema,
  type LiveRunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type {
  NodeTunnelPipeGrant,
  NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { createDeferredPromise, resetSignal, setLoop } from "./utils.ts";

// A plan can contain 64 × 256 characters, each escaped to six JSON characters.
const MAX_FRAME_LENGTH = 128 * 1024;

async function readContext(
  issued: { authorization: NodeTunnelTicket; grant: NodeTunnelPipeGrant },
  signal: AbortSignal,
  progress: boolean,
  activity: boolean,
  update: (snapshot: LiveRunDiagnostics) => void,
) {
  const session = await openRelayTunnel({
    grant: issued.grant,
    ticket: issued.authorization.ticket,
    expectedNodeId: issued.authorization.nodeId,
    client: { kind: "web", version: __OKOU_APP_VERSION__ },
    signal,
  });
  const close = () => {
    return session.close("Run diagnostics stopped");
  };
  signal.addEventListener("abort", close, { once: true });
  const consume = async () => {
    const stream = await session.openStream("svc:agent", { signal });
    if (progress || activity) {
      const writer = stream.writable.getWriter();
      await writer
        .write(
          Uint8Array.of(
            activity ? RUN_ACTIVITY_REQUEST : LIVE_PROGRESS_REQUEST,
          ),
        )
        .finally(() => {
          writer.releaseLock();
        });
    }
    const reader = stream.readable.getReader();
    const decoder = new TextDecoder();
    let pending = "";
    let latest: LiveRunDiagnostics = {};
    while (!signal.aborted) {
      const { done, value } = await reader.read();
      signal.throwIfAborted();
      if (done) {
        return;
      }
      const lines = (pending + decoder.decode(value, { stream: true })).split(
        "\n",
      );
      pending = lines.pop() ?? "";
      if (pending.length > MAX_FRAME_LENGTH) {
        throw new Error("Invalid context frame");
      }
      for (const line of lines) {
        if (line.length > MAX_FRAME_LENGTH) {
          throw new Error("Invalid context frame");
        }
        const frame: unknown = JSON.parse(line);
        const snapshot = liveRunDiagnosticsSchema.parse(frame);
        // Panel frames and native diagnostics have independent cadences.
        if (snapshot.panel && activity) {
          latest = { ...latest, panel: snapshot.panel };
          update(latest);
          continue;
        }
        delete snapshot.panel;
        if (!progress && !activity) {
          delete snapshot.subagents;
          delete snapshot.plan;
        }
        latest = { ...snapshot, panel: latest.panel };
        update(latest);
      }
    }
  };
  await consume().finally(() => {
    signal.removeEventListener("abort", close);
    close();
  });
}

export function createLiveDiagnostics(liveRunId$: Computed<string | null>) {
  type Frame = LiveRunDiagnostics | null;
  const session$ = state<{
    runId: string;
    frame: Frame | Promise<Frame>;
    activity: boolean;
  } | null>(null);
  const pinned$ = state<string | null>(null);
  const target$ = computed((get) => {
    return get(pinned$) ?? get(liveRunId$);
  });
  const frame$ = computed((get) => {
    const session = get(session$);
    return session?.runId === get(target$) ? session.frame : undefined;
  });
  const popover$ = state(false);
  const reset$ = resetSignal();
  const close$ = command(({ get, set }) => {
    set(popover$, false);
    if (get(session$)) {
      set(reset$);
      set(session$, null);
    }
  });
  // A run can finish or leave the transcript window without a popover event.
  const closeIfStale$ = command(({ get, set }, includesTail: boolean) => {
    const session = get(session$);
    if (session && (!includesTail || session.runId !== get(liveRunId$))) {
      set(popover$, false);
      if (!get(pinned$)) {
        set(close$);
      }
    }
  });
  const reconcile$ = command(({ get, set }) => {
    const open = get(pinned$) || get(popover$);
    const runId = get(target$);
    if (!open || !runId) {
      set(close$);
      return;
    }
    const activity = get(pinned$) === runId;
    const current = get(session$);
    if (current?.runId === runId && current.activity === activity) {
      return;
    }
    const signal = set(reset$);
    const first = createDeferredPromise<Frame>(signal);
    set(session$, { runId, activity, frame: first.promise });
    const publish = (frame: Frame) => {
      if (first.settled()) {
        set(session$, { runId, activity, frame });
      } else {
        first.resolve(frame);
      }
    };
    let misses = 0;
    setLoop(
      async () => {
        if (get(target$) !== runId) {
          return true;
        }
        signal.throwIfAborted();
        const connect = async () => {
          const response = await accept(
            get(apiClient$)(nodeTunnelContract).openAgentContext({
              body: { runId },
              fetchOptions: { signal },
            }),
            [200, 400, 403, 404, 409],
            signal,
            { showErrorToast: false },
          );
          signal.throwIfAborted();
          if (response.status !== 200) {
            return response.status;
          }
          const flags = await get(featureSwitches$);
          signal.throwIfAborted();
          await readContext(
            response.body,
            signal,
            flags[FeatureSwitchKey.AgentLiveProgress],
            activity,
            (value) => {
              if (!signal.aborted && get(target$) === runId) {
                misses = 0;
                publish(value);
              }
            },
          );
          return 200;
        };
        const [outcome] = await Promise.allSettled([connect()]);
        if (signal.aborted) {
          return true;
        }
        if (
          ++misses >= 40 ||
          (outcome.status === "fulfilled" &&
            (outcome.value === 403 || outcome.value === 400))
        ) {
          publish(null);
          return true;
        }
        return false;
      },
      1500,
      signal,
      { testIntervalMs: 1500 },
    );
  });
  const pin$ = command(({ set }, pinned: string | null) => {
    set(pinned$, pinned);
    set(reconcile$);
  });
  const openChange$ = command(({ set }, open: boolean) => {
    set(popover$, open);
    set(reconcile$);
  });
  return {
    pin$,
    liveRunId$,
    frame$,
    openChange$,
    close$,
    closeIfStale$,
  };
}
