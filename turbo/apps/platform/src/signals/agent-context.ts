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
import type { SandboxClaim } from "@okouai/api-contracts/contracts/node-tunnel";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import {
  connectNodeTunnelV3,
  type PureBrowserIrohDialer,
} from "@okouai/core/node-tunnel/v3/client";
import { command, computed, state, type Computed, type State } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { pureBrowserIrohDialer$ } from "./node-tunnel-transport.ts";
import {
  createDeferredPromise,
  resetSignal,
  throttleCommand,
} from "./utils.ts";

const CONNECTION_THROTTLE_MS = 1500;
const MAX_FRAME_LENGTH = 128 * 1024;

async function readContext(
  options: {
    readonly issued: SandboxClaim;
    readonly pureBrowserDialer: PureBrowserIrohDialer;
    readonly progress: boolean;
    readonly activity: boolean;
    readonly update: (snapshot: LiveRunDiagnostics) => void;
  },
  signal: AbortSignal,
) {
  const { issued, pureBrowserDialer, progress, activity, update } = options;
  const session = issued.v3
    ? (
        await connectNodeTunnelV3({
          connect: {
            ticket: issued.authorization.ticket,
            ticketExp: issued.authorization.ticketExp,
            target: issued.v3.target,
          },
          client: { kind: "web", version: __OKOU_APP_VERSION__ },
          signal,
          pureBrowserDialer,
        })
      ).session
    : await openRelayTunnel({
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
    signal.throwIfAborted();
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
        if (snapshot.panel && activity) {
          latest = { ...latest, panel: snapshot.panel };
          update(latest);
          continue;
        }
        delete snapshot.panel;
        if (!progress && !activity) {
          delete snapshot.subagents;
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

interface AgentTarget {
  readonly runId: string;
  readonly activity: boolean;
}

interface AgentSnapshot {
  readonly runId: string;
  readonly frame: LiveRunDiagnostics;
}

function createConnect(
  target$: Computed<AgentTarget | null>,
  latest$: State<AgentSnapshot | undefined>,
) {
  const connect$ = command(
    async (
      { get, set },
      { runId, activity }: AgentTarget,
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
      const progress = (await get(featureSwitches$))[
        FeatureSwitchKey.ChatRunActivity
      ];
      signal.throwIfAborted();
      await readContext(
        {
          issued: response.body,
          pureBrowserDialer: get(pureBrowserIrohDialer$),
          progress,
          activity,
          update: (frame) => {
            if (!signal.aborted && get(target$)?.runId === runId) {
              set(latest$, { runId, frame });
            }
          },
        },
        signal,
      );
    },
  );
  return throttleCommand(connect$, CONNECTION_THROTTLE_MS, (target) => {
    return target.runId;
  });
}

export function createAgentStream(
  liveRunId$: Computed<string | null>,
  activityRunId$: Computed<string | null>,
  visible$: State<boolean | null>,
) {
  const openRun$ = state<string | null>(null);
  const target$ = computed((get) => {
    if (get(visible$) === false) {
      return null;
    }
    const activity = get(activityRunId$);
    const open = get(openRun$);
    const runId = activity ?? (open === get(liveRunId$) ? open : null);
    return runId ? { runId, activity: !!activity } : null;
  });
  const latest$ = state<AgentSnapshot | undefined>(undefined);
  const frame$ = computed((get) => {
    const latest = get(latest$);
    return latest && latest.runId === get(target$)?.runId
      ? latest.frame
      : undefined;
  });

  const scheduled$ = createConnect(target$, latest$);
  const reset$ = resetSignal();
  const wake$ = state<(() => void) | undefined>(undefined);
  const connection$ = state<AgentTarget | undefined>(undefined);
  const sync$ = command(({ get, set }) => {
    const target = get(target$);
    const connection = get(connection$);
    if (
      connection &&
      connection.runId === target?.runId &&
      connection.activity === target.activity
    ) {
      return;
    }
    if (connection) {
      set(reset$);
      set(connection$, undefined);
    }
    if (get(latest$)?.runId !== target?.runId) {
      set(latest$, undefined);
    }
    if (target) {
      get(wake$)?.();
    }
  });

  // Only a new demand can wake an idle subscription. No timer runs on disconnect.
  const subscribe$ = command(async ({ get, set }, owner: AbortSignal) => {
    owner.throwIfAborted();
    owner.addEventListener(
      "abort",
      () => {
        set(wake$, undefined);
        set(connection$, undefined);
        set(openRun$, null);
        set(latest$, undefined);
      },
      { once: true },
    );
    while (!owner.aborted) {
      const target = get(target$);
      if (target) {
        const signal = set(reset$, owner);
        set(connection$, target);
        // A transport failure ends this attempt. Only a change of target can
        // bypass the wait for another visible-row sync.
        await Promise.allSettled([set(scheduled$, target, signal)]);
        owner.throwIfAborted();
        if (signal.aborted) {
          continue;
        }
        set(connection$, undefined);
      }
      const next = createDeferredPromise<void>(owner);
      set(wake$, () => {
        return next.resolve;
      });
      await next.promise;
      owner.throwIfAborted();
      set(wake$, undefined);
    }
  });
  const syncRows$ = command(({ get, set }, includesTail: boolean) => {
    if (!includesTail || get(openRun$) !== get(liveRunId$)) {
      set(openRun$, null);
    }
    set(sync$);
  });
  const openChange$ = command(({ get, set }, open: boolean) => {
    set(openRun$, open ? get(liveRunId$) : null);
    set(sync$);
  });
  return { frame$, syncRows$, subscribe$, openChange$ };
}
