import { pageSignal$ } from "./page-signal.ts";
import { chatThreadUsageContract } from "@okouai/api-contracts/client/chat-threads";
import { CHAT_THREAD_USAGE_RUN_LIMIT } from "@okouai/api-contracts/validators/chat-threads";
import {
  RUN_DIAGNOSTICS_RETENTION_MS,
  runDiagnosticsSchema,
  type RunDiagnostics,
} from "@okouai/api-contracts/validators/run-diagnostics";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { now } from "../lib/time.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import type { RunWorkSection } from "./chat-page/run-work-folding.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type {
  NodeTunnelPipeGrant,
  NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { contextSnapshotSchema } from "@okouai/core/node-tunnel/agent-context";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { createDeferredPromise, resetSignal, setLoop } from "./utils.ts";

async function readContext(
  issued: { authorization: NodeTunnelTicket; grant: NodeTunnelPipeGrant },
  signal: AbortSignal,
  update: (snapshot: RunDiagnostics) => void,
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
    const writer = stream.writable.getWriter();
    await writer.write(new Uint8Array([1]));
    writer.releaseLock();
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
        const legacy = contextSnapshotSchema.safeParse(frame);
        update(
          legacy.success
            ? { context: legacy.data }
            : runDiagnosticsSchema.parse(frame),
        );
      }
    }
  };
  await consume().finally(() => {
    signal.removeEventListener("abort", close);
    close();
  });
}

export const diagnosticsEnabled$ = computed(async (get) => {
  const switches = await get(featureSwitches$);
  return (
    switches[FeatureSwitchKey.LiveAgentContext] &&
    switches[FeatureSwitchKey.SandboxNode]
  );
});

function historyBatch(threadId: string, runIds: string[]) {
  return computed(async (get) => {
    const client = get(apiClient$)(chatThreadUsageContract);
    if (!(await get(diagnosticsEnabled$))) {
      return [];
    }
    const res = await accept(
      client.diagnostics({
        params: { id: threadId },
        body: { runIds },
      }),
      [200, 404],
      undefined,
      { showErrorToast: false },
    );
    return res.status === 200 ? res.body.runs : [];
  });
}

function createAgentContext(
  runId: string,
  liveRunId$: Computed<string | null>,
  section?: RunWorkSection,
) {
  const live$ = state<RunDiagnostics | null | Promise<RunDiagnostics | null>>(
    null,
  );
  const history$ = state<ReturnType<typeof historyBatch> | undefined>(
    undefined,
  );
  const section$ = state(section);
  const running$ = computed((get) => {
    return get(liveRunId$) === runId;
  });
  const expired$ = computed((get) => {
    const end = get(section$)?.endTime;
    return (
      !get(running$) &&
      end !== undefined &&
      now() - end >= RUN_DIAGNOSTICS_RETENTION_MS
    );
  });
  const diagnostics$ = computed(async (get) => {
    if (get(expired$)) {
      return undefined;
    }
    const batch = get(history$);
    if (batch) {
      return (await get(batch)).find((run) => {
        return run.runId === runId;
      })?.diagnostics;
    }
    return get(live$);
  });
  const reset$ = resetSignal();
  const connect$ = command(({ get, set }) => {
    const signal = set(reset$, get(pageSignal$));
    // The first frame owns the pending read. Later frames replace the snapshot.
    const first = createDeferredPromise<RunDiagnostics | null>(signal);
    set(live$, first.promise);
    const publish = (value: RunDiagnostics | null) => {
      if (!first.settled()) {
        first.resolve(value);
      } else {
        set(live$, value);
      }
    };
    let misses = 0;
    setLoop(
      async () => {
        if (!get(running$) || !(await get(diagnosticsEnabled$))) {
          if (!signal.aborted) {
            publish(null);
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
              publish(value);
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
    runId,
    diagnostics$,
    running$,
    expired$,
    section$,
    connect$,
    reset$,
    history$,
  };
}
export type AgentContextSignals = ReturnType<typeof createAgentContext>;

// Steering can split one run into multiple sections. Use the full duration
// and retain the latest anchor when streamed messages replace earlier rows.
function workByRun(sections: readonly RunWorkSection[]) {
  const latest = new Map<string, RunWorkSection>();
  for (const section of sections) {
    const previous = latest.get(section.runId);
    latest.set(
      section.runId,
      previous
        ? {
            ...section,
            startTime: previous.startTime,
            hiddenGroups: [...previous.hiddenGroups, ...section.hiddenGroups],
            stepCount: previous.stepCount + section.stepCount,
          }
        : section,
    );
  }
  return latest;
}

export function createAgentContexts(
  threadId: string,
  liveRunId$: Computed<string | null>,
  terminated$: Computed<ReadonlySet<string>>,
) {
  const visible$ = state<ReadonlyMap<string, AgentContextSignals>>(new Map());
  const active$ = state<AgentContextSignals | undefined>(undefined);
  const setup$ = command(({ get, set }, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        const active = get(active$);
        if (active) {
          set(active.reset$);
        }
        set(active$, undefined);
        set(visible$, new Map());
      },
      { once: true },
    );
  });
  const assignHistory$ = command(
    ({ get, set }, items: AgentContextSignals[]) => {
      const terminated = get(terminated$);
      const pending = items.filter((item) => {
        return (
          terminated.has(item.runId) &&
          !get(item.history$) &&
          !get(item.expired$)
        );
      });
      for (let i = 0; i < pending.length; i += CHAT_THREAD_USAGE_RUN_LIMIT) {
        const group = pending.slice(i, i + CHAT_THREAD_USAGE_RUN_LIMIT);
        const batch = historyBatch(
          threadId,
          group.map((item) => {
            return item.runId;
          }),
        );
        for (const item of group) {
          set(item.history$, batch);
        }
      }
    },
  );
  const sync$ = command(({ get, set }, sections: readonly RunWorkSection[]) => {
    const next = new Map<string, AgentContextSignals>();
    const previous = get(visible$);
    const active = get(active$);
    const id = get(liveRunId$);
    for (const [runId, section] of workByRun(sections)) {
      const context =
        previous.get(runId) ?? createAgentContext(runId, liveRunId$, section);
      next.set(runId, context);
      if (get(context.section$) !== section) {
        set(context.section$, section);
      }
    }
    // Begin when the active group is built, even before its first output.
    if (id && !next.has(id)) {
      next.set(id, previous.get(id) ?? createAgentContext(id, liveRunId$));
    }
    const current = id ? next.get(id) : undefined;
    if (current !== active) {
      if (active) {
        set(active.reset$);
      }
      if (current) {
        set(current.connect$);
      }
      set(active$, current);
    }
    // A terminal event can replace the last visible row while its sidebar remains open.
    set(assignHistory$, [...new Map([...previous, ...next]).values()]);
    set(visible$, next);
    return next;
  });
  return { setup$, sync$ };
}
