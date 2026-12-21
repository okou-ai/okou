import { RUN_ACTIVITY_REQUEST } from "@okouai/core/node-tunnel/agent-context";
import {
  liveRunDiagnosticsSchema,
  type LiveRunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "./external/feature-switch.ts";
import {
  nodeTunnelContract,
  threadNodeContract,
} from "@okouai/api-contracts/client/node-tunnel";

import { connectNodeTunnelV3 } from "@okouai/core/node-tunnel/v3/client";
import { command, computed, state, type Computed, type State } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { pureBrowserIrohDialer$ } from "./node-tunnel-transport.ts";
import { detach, Reason, resetSignal, throttleCommand } from "./utils.ts";

const CONNECTION_THROTTLE_MS = 1500;
const MAX_FRAME_LENGTH = 128 * 1024;

interface AgentTarget {
  readonly threadId: string;
  readonly runId: string;
  readonly activity: boolean;
  readonly frame$: State<LiveRunDiagnostics | undefined>;
}

const issue$ = command(
  async ({ get }, { threadId, runId }: AgentTarget, signal: AbortSignal) => {
    const flags = await get(featureSwitches$);
    signal.throwIfAborted();
    if (flags[FeatureSwitchKey.ThreadNodes]) {
      const response = await accept(
        get(apiClient$)(threadNodeContract).connectV3({
          query: { service: "sandbox" },
          body: { threadId, target: "svc:agent:context" },
          fetchOptions: { signal },
        }),
        [200, 400, 403, 404, 409, 503],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (response.status === 200) {
        const { target } = response.body;
        if (target.nodeId !== threadId || target.runId !== runId) {
          return;
        }
        return { connect: response.body, service: "svc:agent:context" };
      }
      // Retire with legacyContext$ when legacy owners and CLI consumers have
      // drained and supported Web builds and rollback targets use Thread nodes.
      if (
        response.status !== 409 ||
        response.body.error.code !== "LEGACY_CONTEXT"
      ) {
        return;
      }
    }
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
    return {
      connect: {
        ticket: issued.authorization.ticket,
        ticketExp: issued.authorization.ticketExp,
        target: issued.v3.target,
      },
      service: "svc:agent",
    };
  },
);

const connect$ = command(
  async ({ get, set }, target: AgentTarget, signal: AbortSignal) => {
    const { activity, frame$ } = target;
    const issued = await set(issue$, target, signal);
    signal.throwIfAborted();
    if (!issued) {
      return;
    }
    const client = { kind: "web" as const, version: __OKOU_APP_VERSION__ };
    const session = (
      await connectNodeTunnelV3({
        connect: issued.connect,
        client,
        signal,
        pureBrowserDialer: get(pureBrowserIrohDialer$),
      })
    ).session;
    const close = () => {
      return session.close("Run diagnostics stopped");
    };
    signal.addEventListener("abort", close, { once: true });
    const consume = async () => {
      signal.throwIfAborted();
      const stream = await session.openStream(issued.service, { signal });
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
  threadId: string,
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
      threadId,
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
  const current$ = state<AgentTarget | null>(null);
  const connection$ = state<Promise<unknown> | null>(null);
  const open$ = command(
    async ({ get, set }, target: AgentTarget, signal: AbortSignal) => {
      // Let a cancelled stream release its throttle slot before reopening it.
      const previous = get(connection$);
      if (previous) {
        await previous;
        signal.throwIfAborted();
      }
      // Both a disconnect and a failed dial end this attempt. Only a new
      // external event can request another, even for the same run.
      const connection = Promise.allSettled([set(scheduled$, target, signal)]);
      set(connection$, connection);
      await connection.finally(() => {
        if (get(connection$) === connection) {
          set(connection$, null);
        }
        if (!signal.aborted) {
          set(current$, null);
        }
      });
    },
  );
  const sync$ = command(({ get, set }, owner: AbortSignal) => {
    owner.throwIfAborted();
    const target = get(target$);
    if (target === get(current$)) {
      return;
    }
    set(current$, target);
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
  return { frame$, syncRows$, subscribe$, openChange$ };
}
