import { RUN_ACTIVITY_REQUEST } from "@okouai/core/node-tunnel/agent-context";
import {
  liveRunDiagnosticsSchema,
  type LiveRunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import { connectNodeTunnelV3 } from "@okouai/core/node-tunnel/v3/client";
import { command, computed, state, type Computed, type State } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { pureBrowserIrohDialer$ } from "./node-tunnel-transport.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  resetSignal,
  throttleCommand,
} from "./utils.ts";

const CONNECTION_THROTTLE_MS = 1500;
const MAX_FRAME_LENGTH = 128 * 1024;

interface AgentTarget {
  readonly runId: string;
  readonly activity: boolean;
  readonly frame$: State<LiveRunDiagnostics | undefined>;
}

const connect$ = command(
  async (
    { get, set },
    { runId, activity, frame$ }: AgentTarget,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const response = await accept(
      get(apiClient$)(nodeTunnelContract).openAgentContext({
        body: { runId },
        fetchOptions: { signal },
      }),
      [200, 400, 403, 404, 409, 503],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (response.status !== 200) {
      return;
    }
    const issued = response.body;
    const client = { kind: "web" as const, version: __OKOU_APP_VERSION__ };
    const session = issued.v3
      ? (
          await connectNodeTunnelV3({
            connect: {
              ticket: issued.authorization.ticket,
              ticketExp: issued.authorization.ticketExp,
              target: issued.v3.target,
            },
            client,
            signal,
            pureBrowserDialer: get(pureBrowserIrohDialer$),
          })
        ).session
      : await openRelayTunnel({
          grant: issued.grant,
          ticket: issued.authorization.ticket,
          expectedNodeId: issued.authorization.nodeId,
          client,
          signal,
        });
    const close = () => {
      return session.close("Run diagnostics stopped");
    };
    signal.addEventListener("abort", close, { once: true });
    const consume = async () => {
      signal.throwIfAborted();
      const stream = await session.openStream("svc:agent", { signal });
      if (activity) {
        const writer = stream.writable.getWriter();
        await writer.write(Uint8Array.of(RUN_ACTIVITY_REQUEST)).finally(() => {
          writer.releaseLock();
        });
      }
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
        if (pending.length > MAX_FRAME_LENGTH) {
          throw new Error("Invalid context frame");
        }
        for (const line of lines) {
          if (line.length > MAX_FRAME_LENGTH) {
            throw new Error("Invalid context frame");
          }
          const frame: unknown = JSON.parse(line);
          const snapshot = liveRunDiagnosticsSchema.parse(frame);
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
        }
      }
    };
    await consume().finally(() => {
      signal.removeEventListener("abort", close);
      close();
    });
  },
);

export function createAgentStream(
  liveRunId$: Computed<string | null>,
  activeRunId$: Computed<string | null>,
  visible$: State<boolean | null>,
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
    return {
      runId,
      activity: !!visible,
      frame$: state<LiveRunDiagnostics | undefined>(undefined),
    };
  });
  const frame$ = computed((get) => {
    const target = get(target$);
    return target && get(target.frame$);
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
  const subscribe$ = command(async ({ get, set }, owner: AbortSignal) => {
    owner.throwIfAborted();
    let current: AgentTarget | null = null;
    let next: DeferredPromise<void> | undefined;
    const sync = () => {
      if (get(target$) === current) {
        return;
      }
      if (current) {
        set(reset$);
      } else if (next && !next.settled()) {
        next.resolve();
      }
    };
    set(onSync$, () => {
      return sync;
    });
    owner.addEventListener(
      "abort",
      () => {
        set(onSync$, undefined);
        set(openRun$, null);
      },
      { once: true },
    );
    while (!owner.aborted) {
      current = get(target$);
      if (current) {
        const signal = set(reset$, owner);
        await Promise.allSettled([set(scheduled$, current, signal)]);
        owner.throwIfAborted();
        if (signal.aborted) {
          continue;
        }
        current = null;
      }
      // A closed stream waits for external demand, with no retry timer.
      next = createDeferredPromise<void>(owner);
      await next.promise;
    }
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
  return { frame$, syncRows$, subscribe$, openChange$ };
}
