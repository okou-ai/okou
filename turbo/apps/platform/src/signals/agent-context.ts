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
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "./external/feature-switch.ts";
import type { ChatEventSignals } from "./chat-page/chat-event-signals.ts";
import { monotonicNow } from "../lib/time.ts";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { createDeferredPromise, resetSignal, setLoop } from "./utils.ts";

async function readContext(
  issued: { authorization: NodeTunnelTicket; grant: NodeTunnelPipeGrant },
  signal: AbortSignal,
  probe: ((ms: number) => void) | undefined,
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
    const start = monotonicNow();
    if (probe) {
      const writer = stream.writable.getWriter();
      await writer.write(new TextEncoder().encode("?"));
      writer.releaseLock();
    }
    let answered = false;
    const reader = stream.readable.getReader();
    const decoder = new TextDecoder();
    let pending = "";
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
      if (pending.length > 2048) {
        throw new Error("Invalid context frame");
      }
      for (const line of lines) {
        if (probe && line === '"pong"') {
          if (!answered) {
            answered = true;
            probe(Math.round(monotonicNow() - start));
          }
          continue;
        }
        const frame: unknown = JSON.parse(line);
        update(liveRunDiagnosticsSchema.parse(frame));
      }
    }
  };
  await consume().finally(() => {
    signal.removeEventListener("abort", close);
    close();
  });
}

function createLiveControls(
  liveRunId$: Computed<string | null>,
  sendEvent$: ChatEventSignals["sendEvent$"],
) {
  // The tunnel measures transport only. All mutations use the authenticated
  // chat journal so that the normal admission and replay rules still apply.
  const interrupt$ = command(
    async ({ get, set }, runId: string, signal: AbortSignal) => {
      if (get(liveRunId$) !== runId) {
        return;
      }
      await set(
        sendEvent$,
        { kind: "interrupt", interruptsRunId: runId },
        signal,
      );
    },
  );
  const steer$ = command(
    async ({ get, set }, runId: string, text: string, signal: AbortSignal) => {
      const prompt = text.trim();
      if (!prompt) {
        return;
      }
      const switches = await get(featureSwitches$);
      signal.throwIfAborted();
      if (get(liveRunId$) !== runId) {
        return;
      }
      await set(
        sendEvent$,
        {
          kind: "input",
          delivery: "run",
          prompt,
          hasTextContent: true,
          userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
          realAgentInPreview: switches[FeatureSwitchKey.RealAgentInPreview],
        },
        signal,
      );
    },
  );
  return { steer$, interrupt$ };
}

export function createLiveDiagnostics(
  liveRunId$: Computed<string | null>,
  sendEvent$: ChatEventSignals["sendEvent$"],
) {
  const reply$ = state<{ runId: string; ms: number } | null>(null);
  const roundTrip$ = computed((get) => {
    const reply = get(reply$);
    return reply && reply.runId === get(liveRunId$) ? reply.ms : null;
  });
  type Frame = LiveRunDiagnostics | null;
  const session$ = state<{
    runId: string;
    frame: Frame | Promise<Frame>;
  } | null>(null);
  const frame$ = computed((get) => {
    const session = get(session$);
    return session?.runId === get(liveRunId$) ? session.frame : undefined;
  });
  const reset$ = resetSignal();
  const close$ = command(({ get, set }) => {
    if (get(session$)) {
      set(reset$);
      set(reply$, null);
      set(session$, null);
    }
  });
  // A run can finish or leave the transcript window without a popover event.
  const closeIfStale$ = command(({ get, set }, includesTail: boolean) => {
    const session = get(session$);
    if (session && (!includesTail || session.runId !== get(liveRunId$))) {
      set(close$);
    }
  });
  const openChange$ = command(({ get, set }, open: boolean) => {
    const runId = get(liveRunId$);
    if (!open || !runId) {
      set(close$);
      return;
    }
    if (get(session$)?.runId === runId) {
      return;
    }
    const signal = set(reset$);
    const first = createDeferredPromise<Frame>(signal);
    set(session$, { runId, frame: first.promise });
    const publish = (frame: Frame) => {
      if (first.settled()) {
        set(session$, { runId, frame });
      } else {
        first.resolve(frame);
      }
    };
    let misses = 0;
    setLoop(
      async () => {
        if (get(liveRunId$) !== runId) {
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
          const enabled = (await get(featureSwitches$))[
            FeatureSwitchKey.LiveAgentControl
          ];
          signal.throwIfAborted();
          const acknowledge = (ms: number) => {
            if (!signal.aborted && get(liveRunId$) === runId) {
              set(reply$, { runId, ms });
            }
          };
          await readContext(
            response.body,
            signal,
            enabled ? acknowledge : undefined,
            (value) => {
              if (!signal.aborted && get(liveRunId$) === runId) {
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
        set(reply$, null);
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
  return {
    liveRunId$,
    roundTrip$,
    ...createLiveControls(liveRunId$, sendEvent$),
    frame$,
    openChange$,
    close$,
    closeIfStale$,
  };
}
