import {
  HARNESS_VERSION_REQUEST,
  RUN_ACTIVITY_REQUEST,
} from "@okouai/core/node-tunnel/agent-context";
import {
  liveRunDiagnosticsSchema,
  type LiveRunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { threadNodeContract } from "@okouai/api-contracts/client/node-tunnel";

import { tryConnectBrowserSession } from "@okouai/tunnel-wasm";
import { createNodeSubscription } from "@okouai/core/node-tunnel/subscription";
import { command, computed, state, type Computed, type State } from "ccstate";
import pLimit from "p-limit";
import { accept } from "../lib/accept.ts";
import { sentryLogContext } from "../lib/sentry-log-context.ts";
import { monotonicNow } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { logger } from "./log.ts";
import { pureBrowserIrohDialer$ } from "./node-tunnel-transport.ts";
import { detach, Reason, resetSignal, throttleCommand } from "./utils.ts";

const L = logger("RunDiagnostics");
const SERVICE = "svc:agent:context";
const CONNECTION_THROTTLE_MS = 1500;
const MAX_FRAME_LENGTH = 128 * 1024;

function createAgentTarget(threadId: string, runId: string, activity: boolean) {
  // Undefined while waiting for the first frame, null after a lost stream.
  const frame$ = state<LiveRunDiagnostics | null | undefined>(undefined);
  const unavailable$ = state(false);
  return {
    runId,
    activity,
    unavailable$: computed((get) => {
      return get(unavailable$);
    }),
    dial$: createContextDial(threadId, runId, unavailable$),
    frame$: computed((get) => {
      return get(frame$);
    }),
    pause$: command(({ set }) => {
      set(frame$, null);
    }),
    receiveFrame$: command(({ set }, snapshot: LiveRunDiagnostics) => {
      // Panel updates and usage samples arrive independently, including after reconnect.
      set(frame$, (previous) => {
        if (activity && snapshot.panel) {
          return { ...previous, panel: snapshot.panel };
        }
        return {
          ...snapshot,
          panel: previous?.panel,
          subagents: activity ? snapshot.subagents : undefined,
        };
      });
    }),
  } as const;
}

type AgentTarget = ReturnType<typeof createAgentTarget>;

function createContextDial(
  threadId: string,
  runId: string,
  unavailable$: State<boolean>,
) {
  const rejected$ = state<string | undefined>(undefined);
  return command(async ({ get, set }, signal: AbortSignal) => {
    const response = await accept(
      get(apiClient$)(threadNodeContract).connectV3({
        query: { service: "sandbox" },
        body: { threadId, target: SERVICE },
        fetchOptions: { signal },
      }),
      [200, 400, 403, 404, 503],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (response.status !== 200) {
      return;
    }
    const { target } = response.body;
    if (target.nodeId !== threadId || target.runId !== runId) {
      return;
    }
    if (!target.publicationEpoch) {
      throw new Error("Missing publication epoch in browser diagnostics grant");
    }
    // A new ticket can still point at the publication the Node just rejected.
    const publication = `${target.endpointId}:${target.publicationEpoch}`;
    if (publication === get(rejected$)) {
      return;
    }
    const started = monotonicNow();
    const result = await tryConnectBrowserSession({
      connect: response.body,
      client: { kind: "web", version: __OKOU_APP_VERSION__ },
      signal,
      pureBrowserDialer: get(pureBrowserIrohDialer$),
    });
    if (typeof result !== "string") {
      return result;
    }
    signal.throwIfAborted();
    if (result === "timed-out" || result === "peer-refused") {
      set(unavailable$, true);
      // A Run that ends after the grant can refuse the connection during shutdown.
      if (result === "timed-out") {
        L.error(
          "QUIC connection timed out while opening live Run diagnostics",
          sentryLogContext({
            tags: { "tunnel.phase": "quic_connect", "tunnel.service": SERVICE },
            contexts: {
              tunnel: {
                run_id: runId,
                dial_ms: Math.round(monotonicNow() - started),
                relay_candidate_count: target.relayUrls.length,
                relay_wake_requested: target.relayWakeRequested ?? null,
              },
            },
          }),
        );
      }
      return;
    }
    set(rejected$, publication);
    return result === "publication_stale" ? result : undefined;
  });
}

const connect$ = command(
  async ({ set }, target: AgentTarget, signal: AbortSignal) => {
    const { activity, receiveFrame$ } = target;
    const session = await set(target.dial$, signal);
    if (!session || session === "publication_stale") {
      return session;
    }
    if (signal.aborted) {
      session.close("Run diagnostics stopped");
      signal.throwIfAborted();
    }
    const close = () => {
      return session.close("Run diagnostics stopped");
    };
    signal.addEventListener("abort", close, { once: true });
    const subscription = createNodeSubscription(SERVICE, signal);
    const requestDiagnostics = async () => {
      const stream = await session.openStream(SERVICE, { signal });
      signal.throwIfAborted();
      const request = activity
        ? Uint8Array.of(RUN_ACTIVITY_REQUEST, HARNESS_VERSION_REQUEST)
        : Uint8Array.of(HARNESS_VERSION_REQUEST);
      const writer = stream.writable.getWriter();
      await writer.write(request).finally(() => {
        writer.releaseLock();
      });
      return stream.readable;
    };
    let ended = false;
    const consume = async () => {
      const body = await subscription.open(requestDiagnostics());
      signal.throwIfAborted();
      // A withdrawn publisher still pauses live updates until the next demand.
      if (!body) {
        return;
      }
      const decoder = new TextDecoder();
      let pending = "";
      for await (const value of subscription.read(body)) {
        signal.throwIfAborted();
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
          set(receiveFrame$, liveRunDiagnosticsSchema.parse(frame));
        }
      }
      ended = true;
    };
    return consume().finally(() => {
      signal.removeEventListener("abort", close);
      close();
      if (!ended && !signal.aborted) {
        set(target.pause$);
      }
    });
  },
);

export function createAgentStream(
  threadId: string,
  liveRunId$: Computed<string | null>,
  activeRunId$: Computed<string | null>,
  visible$: State<boolean | null>,
  warmRunId$: Computed<Promise<string | null>>,
) {
  const openRun$ = state<string | null>(null);
  // When the panel owns the stream, opening the popover doesn't change its target.
  const target$ = computed((get): AgentTarget | null => {
    const visible = get(visible$);
    if (visible === false) {
      return null;
    }
    const runId = visible ? get(activeRunId$) : get(openRun$);
    if (!runId || (!visible && runId !== get(liveRunId$))) {
      return null;
    }
    return createAgentTarget(threadId, runId, !!visible);
  });
  const frame$ = computed((get) => {
    const target = get(target$);
    return target ? get(target.frame$) : undefined;
  });
  const unavailable$ = computed((get) => {
    const target = get(target$);
    return target !== null && get(target.unavailable$);
  });

  const scheduled$ = throttleCommand(
    connect$,
    CONNECTION_THROTTLE_MS,
    (target) => {
      return target.runId;
    },
  );
  const reset$ = resetSignal();
  const onSync$ = state<(() => void) | undefined>(undefined);
  const current$ = state<AgentTarget | null>(null);
  const streamSlot$ = computed(() => {
    return pLimit(1);
  });
  const open$ = command(
    async ({ get, set }, target: AgentTarget, signal: AbortSignal) => {
      if (target.activity && get(openRun$) !== target.runId) {
        const warmRunId = await get(warmRunId$);
        signal.throwIfAborted();
        // A tab can hide or the Run can finish while saved activity loads.
        if (warmRunId !== target.runId || get(target$) !== target) {
          return;
        }
      }
      set(current$, target);
      // Let a cancelled stream release its throttle slot before reopening it.
      await get(streamSlot$)(async () => {
        signal.throwIfAborted();
        const result = await set(scheduled$, target, signal);
        signal.throwIfAborted();
        if (result === "publication_stale" && get(target$) === target) {
          await set(scheduled$, target, signal);
        }
      }).finally(() => {
        if (!signal.aborted) {
          set(current$, null);
        }
      });
    },
  );
  const sync$ = command(({ get, set }, owner: AbortSignal) => {
    owner.throwIfAborted();
    const target = get(target$);
    if (target === get(current$) || get(unavailable$)) {
      return;
    }
    set(current$, null);
    const signal = set(reset$, owner);
    if (target) {
      detach(set(open$, target, signal), Reason.Daemon, "Run diagnostics");
    }
  });
  const subscribe$ = command(({ get, set }, owner: AbortSignal) => {
    owner.throwIfAborted();
    if (get(onSync$)) {
      set(reset$);
      set(current$, null);
    }
    const sync = () => {
      set(sync$, owner);
    };
    set(onSync$, () => {
      return sync;
    });
    owner.addEventListener(
      "abort",
      () => {
        if (get(onSync$) === sync) {
          set(onSync$, undefined);
          set(current$, null);
          set(openRun$, null);
        }
      },
      { once: true },
    );
    sync();
  });
  const syncRows$ = command(({ get, set }, includesTail: boolean) => {
    if (!includesTail || get(openRun$) !== get(liveRunId$)) {
      set(openRun$, null);
    }
    get(onSync$)?.();
  });
  const openChange$ = command(({ get, set }, open: boolean) => {
    set(openRun$, open ? get(liveRunId$) : null);
    get(onSync$)?.();
  });
  return { frame$, unavailable$, syncRows$, subscribe$, openChange$ };
}
