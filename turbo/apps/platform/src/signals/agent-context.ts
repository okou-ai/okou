import { pageSignal$ } from "./page-signal.ts";
import {
  liveRunDiagnosticsSchema,
  type LiveRunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type {
  NodeTunnelPipeGrant,
  NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { LIVE_RATE_PROTOCOL } from "@okouai/core/node-tunnel/agent-context";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { resetSignal, setLoop } from "./utils.ts";

async function readContext(
  issued: { authorization: NodeTunnelTicket; grant: NodeTunnelPipeGrant },
  signal: AbortSignal,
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
    const stream = await session.openStream("svc:agent", {
      signal,
      protocol: LIVE_RATE_PROTOCOL,
    });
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

const diagnosticsEnabled$ = computed(async (get) => {
  const switches = await get(featureSwitches$);
  return (
    switches[FeatureSwitchKey.LiveAgentContext] &&
    switches[FeatureSwitchKey.SandboxNode]
  );
});

// Only the current run owns a stream. A new run must never show a frame from
// the previous one, even before the transcript has finished reconciling.
export function createLiveDiagnostics(liveRunId$: Computed<string | null>) {
  const active$ = state<string | null>(null);
  const frame$ = state<LiveRunDiagnostics | null>(null);
  const live$ = computed((get) => {
    return get(liveRunId$) === get(active$) ? get(frame$) : null;
  });
  const reset$ = resetSignal();
  const setup$ = command(({ set }, owner: AbortSignal) => {
    owner.addEventListener(
      "abort",
      () => {
        set(reset$);
        set(active$, null);
        set(frame$, null);
      },
      { once: true },
    );
  });
  const sync$ = command(({ get, set }) => {
    const runId = get(liveRunId$);
    if (get(active$) === runId) {
      return;
    }
    const signal = set(reset$, get(pageSignal$));
    set(active$, runId);
    set(frame$, null);
    if (!runId) {
      return;
    }
    let misses = 0;
    setLoop(
      async () => {
        if (get(liveRunId$) !== runId || !(await get(diagnosticsEnabled$))) {
          if (!signal.aborted) {
            set(frame$, null);
          }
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
          await readContext(response.body, signal, (value) => {
            if (!signal.aborted) {
              misses = 0;
              set(frame$, value);
            }
          });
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
          set(frame$, null);
          return true;
        }
        return false;
      },
      1500,
      signal,
      { testIntervalMs: 1500 },
    );
  });
  return { live$, setup$, sync$ };
}
