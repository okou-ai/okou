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
  SandboxV3Connect,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { openRelayTunnel } from "@okouai/core/node-tunnel/index";
import {
  connectNodeTunnelV3,
  type PureBrowserIrohDialer,
} from "@okouai/core/node-tunnel/v3/client";
import { generateEphemeralIrohIdentity } from "@okouai/core/node-tunnel/v3/crypto";
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { pureBrowserIrohDialer$ } from "./node-tunnel-transport.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  resetSignal,
  setLoop,
} from "./utils.ts";

// A plan can contain 64 × 256 characters, each escaped to six JSON characters.
const MAX_FRAME_LENGTH = 128 * 1024;

async function readContext(
  options: {
    readonly issued: {
      readonly authorization: NodeTunnelTicket;
      readonly grant: NodeTunnelPipeGrant;
      readonly v3?: SandboxV3Connect;
    };
    readonly pureBrowserDialer: PureBrowserIrohDialer;
    readonly clientIdentitySeedHex?: string;
    readonly progress: boolean;
    readonly activity: boolean;
    readonly update: (snapshot: LiveRunDiagnostics) => void;
  },
  signal: AbortSignal,
) {
  const {
    issued,
    pureBrowserDialer,
    clientIdentitySeedHex,
    progress,
    activity,
    update,
  } = options;
  const session = issued.v3
    ? (
        await connectNodeTunnelV3({
          connect: {
            ticket: issued.authorization.ticket,
            ticketExp: issued.authorization.ticketExp,
            target: issued.v3.target,
            localBridges: issued.v3.localBridges,
          },
          client: { kind: "web", version: __OKOU_APP_VERSION__ },
          signal,
          pureBrowserDialer,
          ...(clientIdentitySeedHex ? { clientIdentitySeedHex } : {}),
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

function createDiagnosticsFrames(target$: Computed<string | null>) {
  type Frame = LiveRunDiagnostics | null;
  const session$ = state<{
    runId: string;
    frame: Frame | Promise<Frame>;
    pending?: DeferredPromise<Frame>;
    activity: boolean;
  } | null>(null);
  const frame$ = computed((get) => {
    const session = get(session$);
    return session?.runId === get(target$) ? session.frame : undefined;
  });
  const begin$ = command(
    ({ set }, runId: string, activity: boolean, signal: AbortSignal) => {
      const first = createDeferredPromise<Frame>(signal);
      set(session$, { runId, activity, frame: first.promise, pending: first });
    },
  );
  const receiveFrame$ = command(
    ({ get, set }, frame: Frame, signal: AbortSignal) => {
      const session = get(session$);
      if (signal.aborted || !session || session.runId !== get(target$)) {
        return;
      }
      session.pending?.resolve(frame);
      set(session$, {
        runId: session.runId,
        activity: session.activity,
        frame,
      });
    },
  );
  return { session$, frame$, begin$, receiveFrame$ };
}

async function connectLiveDiagnosticsOnce(
  options: {
    readonly openTicket: (
      body: { readonly runId: string; readonly clientEndpointId?: string },
      signal: AbortSignal,
    ) => Promise<
      | {
          readonly status: 200;
          readonly body: {
            readonly authorization: NodeTunnelTicket;
            readonly grant: NodeTunnelPipeGrant;
            readonly v3?: SandboxV3Connect;
          };
        }
      | { readonly status: 400 | 403 | 404 | 409 }
    >;
    readonly readProgressFlag: () => Promise<boolean>;
    readonly pureBrowserDialer: PureBrowserIrohDialer;
    readonly runId: string;
    readonly activity: boolean;
    readonly update: (snapshot: LiveRunDiagnostics) => void;
  },
  signal: AbortSignal,
): Promise<number> {
  const clientIdentity = await generateEphemeralIrohIdentity();
  signal.throwIfAborted();
  const response = await options.openTicket(
    {
      runId: options.runId,
      ...(clientIdentity
        ? { clientEndpointId: clientIdentity.endpointId }
        : {}),
    },
    signal,
  );
  signal.throwIfAborted();
  if (response.status !== 200) {
    return response.status;
  }
  const progress = await options.readProgressFlag();
  signal.throwIfAborted();
  await readContext(
    {
      issued: response.body,
      pureBrowserDialer: options.pureBrowserDialer,
      ...(clientIdentity
        ? { clientIdentitySeedHex: clientIdentity.seedHex }
        : {}),
      progress,
      activity: options.activity,
      update: options.update,
    },
    signal,
  );
  return 200;
}

export function createLiveDiagnostics(liveRunId$: Computed<string | null>) {
  const activityRunId$ = state<string | null>(null);
  const target$ = computed((get) => {
    return get(activityRunId$) ?? get(liveRunId$);
  });
  const { session$, frame$, begin$, receiveFrame$ } =
    createDiagnosticsFrames(target$);
  const popover$ = state(false);
  const reset$ = resetSignal();
  const close$ = command(({ get, set }) => {
    set(popover$, false);
    set(activityRunId$, null);
    if (get(session$)) {
      set(reset$);
      set(session$, null);
    }
  });
  const reconcile$ = command(({ get, set }) => {
    const open = get(activityRunId$) || get(popover$);
    const runId = get(target$);
    if (!open || !runId) {
      set(close$);
      return;
    }
    const activity = get(activityRunId$) === runId;
    const current = get(session$);
    if (current?.runId === runId && current.activity === activity) {
      return;
    }
    const signal = set(reset$);
    set(begin$, runId, activity, signal);
    let misses = 0;
    setLoop(
      async () => {
        if (get(target$) !== runId) {
          return true;
        }
        signal.throwIfAborted();
        const [outcome] = await Promise.allSettled([
          connectLiveDiagnosticsOnce(
            {
              openTicket: (body, abortSignal) => {
                return accept(
                  get(apiClient$)(nodeTunnelContract).openAgentContext({
                    body,
                    fetchOptions: { signal: abortSignal },
                  }),
                  [200, 400, 403, 404, 409],
                  abortSignal,
                  { showErrorToast: false },
                );
              },
              readProgressFlag: async () => {
                return (await get(featureSwitches$))[
                  FeatureSwitchKey.ChatRunActivity
                ];
              },
              pureBrowserDialer: get(pureBrowserIrohDialer$),
              runId,
              activity,
              update: (value) => {
                if (!signal.aborted && get(target$) === runId) {
                  misses = 0;
                  set(receiveFrame$, value, signal);
                }
              },
            },
            signal,
          ),
        ]);
        if (signal.aborted) {
          return true;
        }
        if (
          ++misses >= 40 ||
          (outcome.status === "fulfilled" &&
            (outcome.value === 403 || outcome.value === 400))
        ) {
          set(receiveFrame$, null, signal);
          return true;
        }
        return false;
      },
      1500,
      signal,
      { testIntervalMs: 1500 },
    );
  });
  const syncRows$ = command(
    ({ get, set }, runId: string | null, includesTail: boolean) => {
      const session = get(session$);
      if (
        get(popover$) &&
        (!includesTail || session?.runId !== get(liveRunId$))
      ) {
        set(popover$, false);
      } else if (get(activityRunId$) === runId) {
        return;
      }
      set(activityRunId$, runId);
      set(reconcile$);
    },
  );
  const openChange$ = command(({ set }, open: boolean) => {
    set(popover$, open);
    set(reconcile$);
  });
  return {
    syncRows$,
    activityRunId$: computed((get) => {
      return get(activityRunId$);
    }),
    liveRunId$,
    frame$,
    openChange$,
    close$,
  };
}
