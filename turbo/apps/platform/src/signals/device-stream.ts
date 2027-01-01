import { agentChannel } from "@okouai/core/node-tunnel/agent";
import { openResourceStream } from "@okouai/core/node-tunnel/resources";
import type {
  IrohSessionStats,
  NodeTunnelSession,
  NodeTunnelStream,
} from "@okouai/core/node-tunnel/session";
import { LocalBridgeResponseError } from "@okouai/core/node-tunnel/v3/loopback";
import { command, computed, state, type Command } from "ccstate";
import { number, object, string, type infer as Infer } from "zod";
import { captureNodeResourceStartup } from "../lib/posthog.ts";
import { captureSentryLogError } from "../lib/sentry.ts";
import { monotonicNow } from "../lib/time.ts";
import { tryAcquireControl$ } from "./node-tunnel-transport.ts";
import { openBrowserStream$ } from "./open-browser-stream.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "./remote-device-directory.ts";
import { reverifyWithPrompt$ } from "./reverification.ts";
import { detach, Reason, resetSignal } from "./utils.ts";

type AgentFrame = Awaited<
  ReturnType<ReturnType<typeof agentChannel>["receive"]>
>;
export type AgentListFrame = Extract<
  AgentFrame,
  { type: "agents" | "agentStatus" }
>;

const resourceSnapshot = object({
  host: string().nullable(),
  os: string(),
  cores: number(),
  cpuIdle: number(),
  load: number(),
  memoryAvailable: number(),
  memoryTotal: number(),
  diskAvailable: number().nullable(),
  diskTotal: number().nullable(),
  gpu: object({ name: string(), idle: number() }).nullable(),
  rx: number(),
  tx: number(),
  nodeCpu: number().nullable(),
  nodeMemory: number().nullable(),
});
type Traffic = {
  readonly at: number;
  readonly tx: number;
  readonly rx: number;
};
export type ResourceSample = Infer<typeof resourceSnapshot> & {
  readonly stale?: boolean;
  readonly network: IrohSessionStats | undefined;
  readonly traffic: readonly Traffic[];
};
export type ResourceFrame =
  | { readonly type: "sample"; readonly sample: ResourceSample }
  | { readonly type: "stale" };

type Phase = "subscribing" | "live" | "disconnected" | "verify" | "offline";

type DeviceStreamSubscription =
  | {
      readonly deviceId: string;
      readonly topic: "agentList";
      readonly loopCommand$: Command<void, [AgentListFrame]>;
    }
  | {
      readonly deviceId: string;
      readonly topic: "resources";
      readonly loopCommand$: Command<void, [ResourceFrame]>;
    };

// The node emits one JSON data line per event. A frame can span network chunks.
async function* resourceSamples(body: AsyncIterable<Uint8Array>) {
  const decoder = new TextDecoder();
  let pending = "";
  let last: Infer<typeof resourceSnapshot> | undefined;
  for await (const value of body) {
    pending += decoder.decode(value, { stream: true });
    if (pending.length > 65_536) {
      throw new Error("Oversized node resource event");
    }
    const events = pending.split("\n\n");
    pending = events.pop() ?? "";
    for (const event of events) {
      if (event.startsWith("data: ")) {
        last = resourceSnapshot.parse(JSON.parse(event.slice(6)));
        yield last;
      } else if (event === ": keepalive" && last) {
        // The node emits this instead of repeating an identical sample.
        yield last;
      }
    }
  }
}

const readAgentList$ = command(
  async (
    { set },
    deviceId: string,
    loopCommand$: Command<void, [AgentListFrame]>,
    setPhase$: Command<void, [Phase]>,
    signal: AbortSignal,
  ) => {
    let failure: Phase = "disconnected";
    using _subscription = {
      [Symbol.dispose]() {
        if (!signal.aborted) {
          set(setPhase$, failure);
        }
      },
    };
    const response = await set(
      openBrowserStream$,
      deviceId,
      "agentList",
      signal,
    );
    if (response.status !== 200) {
      if (
        response.status === 403 &&
        response.body.error.code === "REVERIFICATION_REQUIRED"
      ) {
        failure = "verify";
      }
      return;
    }
    const { stream, close } = response.body;
    using _stream = {
      [Symbol.dispose]() {
        signal.removeEventListener("abort", close);
        close();
      },
    };
    signal.throwIfAborted();
    signal.addEventListener("abort", close, { once: true });
    const channel = agentChannel(stream);
    await channel.send({ type: "list" });
    signal.throwIfAborted();
    while (!signal.aborted) {
      const frame = await channel.receive();
      signal.throwIfAborted();
      if (frame.type !== "agents" && frame.type !== "agentStatus") {
        throw new Error("Unexpected Agent list response");
      }
      set(loopCommand$, frame);
      if (frame.type === "agents") {
        set(setPhase$, "live");
      }
    }
  },
);

const readResources$ = command(
  async (
    { set },
    deviceId: string,
    loopCommand$: Command<void, [ResourceFrame]>,
    setPhase$: Command<void, [Phase]>,
    signal: AbortSignal,
  ) => {
    using _subscription = {
      [Symbol.dispose]() {
        if (!signal.aborted) {
          set(loopCommand$, { type: "stale" });
          set(setPhase$, "disconnected");
        }
      },
    };
    const started = monotonicNow();
    const control = await set(tryAcquireControl$, deviceId, signal);
    signal.throwIfAborted();
    if (control.kind === "error") {
      if (control.error instanceof LocalBridgeResponseError) {
        captureSentryLogError("NodeResources", [control.error]);
      }
      return;
    }
    const authenticatedMs = Math.round(monotonicNow() - started);
    const { session, release } = control.lease;
    using _lease = {
      [Symbol.dispose]() {
        release();
      },
    };
    const stream = await openResourceStream(session, signal);
    signal.throwIfAborted();
    if (stream instanceof LocalBridgeResponseError) {
      captureSentryLogError("NodeResources", [stream]);
      return;
    }
    if (!stream) {
      return;
    }
    let traffic: readonly Traffic[] = [];
    for await (const value of resourceSamples(stream)) {
      signal.throwIfAborted();
      const at = monotonicNow();
      if (traffic.length === 0) {
        captureNodeResourceStartup({
          direct: session.welcome.transportPath === "direct",
          authenticatedMs,
          firstDataMs: Math.round(at - started),
        });
        set(setPhase$, "live");
      }
      traffic = [
        ...traffic.slice(-29).filter((point) => {
          return at - point.at < 30_000;
        }),
        { at, tx: value.tx, rx: value.rx },
      ];
      set(loopCommand$, {
        type: "sample",
        sample: {
          ...value,
          network: session.networkStats?.(),
          traffic,
        },
      });
    }
  },
);

// The subscription owns the Control lease, framing and initial request.
// Resuming it only replays read-only subscription setup, never interactive input.
function createDeviceStreamLoop(
  subscription: DeviceStreamSubscription,
  owner: AbortSignal,
) {
  const phase$ = state<Phase>("offline");
  const reset$ = resetSignal();
  const setPhase$ = command(({ set }, phase: Phase) => {
    set(phase$, phase);
  });

  // Host updates and returning connectivity may overlap. Only a stopped
  // reader can be replaced, and a verification challenge gates that too.
  const ensure$ = command(({ get, set }, verified = false) => {
    const phase = get(phase$);
    if (
      owner.aborted ||
      phase === "live" ||
      phase === "subscribing" ||
      (phase === "verify" && !verified)
    ) {
      return;
    }
    set(phase$, "subscribing");
    const signal = set(reset$, owner);
    const reader =
      subscription.topic === "agentList"
        ? set(
            readAgentList$,
            subscription.deviceId,
            subscription.loopCommand$,
            setPhase$,
            signal,
          )
        : set(
            readResources$,
            subscription.deviceId,
            subscription.loopCommand$,
            setPhase$,
            signal,
          );
    detach(reader, Reason.Daemon, subscription.topic);
  });
  const suspend$ = command(({ get, set }) => {
    set(reset$);
    if (get(phase$) !== "verify") {
      set(phase$, "offline");
    }
  });
  return {
    phase$: computed((get) => {
      return get(phase$);
    }),
    ensure$,
    suspend$,
  };
}
export type DeviceStreamLoop = ReturnType<typeof createDeviceStreamLoop>;

export const setDeviceStreamLoop$ = command(
  ({ set }, subscription: DeviceStreamSubscription, signal: AbortSignal) => {
    const loop = createDeviceStreamLoop(subscription, signal);
    set(loop.ensure$);
    return loop;
  },
);

export type OpenedDeviceSession =
  | {
      readonly ok: true;
      readonly session: NodeTunnelSession;
      readonly stream: NodeTunnelStream;
      close(): void;
    }
  | { readonly ok: false; readonly phase: "denied" | "disconnected" };

// Shared headless opener for verified agent/terminal streams (no DOM element).
export const openDeviceSessionStream$ = command(
  async (
    { get, set },
    options: {
      readonly deviceId: string;
      readonly target: "agent" | "terminal";
      readonly requireDirectoryCapability: boolean;
      readonly passive?: boolean;
    },
    signal: AbortSignal,
  ): Promise<OpenedDeviceSession> => {
    if (options.requireDirectoryCapability) {
      const devices = await get(remoteDeviceDirectory$);
      signal.throwIfAborted();
      if (!terminalDevice(devices, options.deviceId)[options.target]) {
        return { ok: false, phase: "denied" };
      }
    }
    const verified = await set(
      reverifyWithPrompt$,
      options.passive ? "silent" : null,
      signal,
    );
    signal.throwIfAborted();
    if (!verified) {
      return { ok: false, phase: "denied" };
    }
    const response = await set(
      openBrowserStream$,
      options.deviceId,
      options.target,
      signal,
    );
    signal.throwIfAborted();
    if (response.status !== 200) {
      return {
        ok: false,
        phase:
          response.status === 403 || response.status === 404
            ? "denied"
            : "disconnected",
      };
    }
    const { close, session, stream } = response.body;
    if (signal.aborted) {
      close();
      signal.throwIfAborted();
    }
    signal.addEventListener("abort", close, { once: true });
    return {
      ok: true,
      session,
      stream,
      close() {
        signal.removeEventListener("abort", close);
        close();
      },
    };
  },
);
