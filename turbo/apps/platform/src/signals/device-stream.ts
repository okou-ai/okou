import { agentChannel } from "@okouai/core/node-tunnel/agent";
import { command, computed, state, type Command } from "ccstate";
import { openBrowserStream$ } from "./open-browser-stream.ts";
import { detach, Reason, resetSignal } from "./utils.ts";

type AgentFrame = Awaited<
  ReturnType<ReturnType<typeof agentChannel>["receive"]>
>;
export type AgentListFrame = Extract<
  AgentFrame,
  { type: "agents" | "agentStatus" }
>;
type Phase = "subscribing" | "live" | "disconnected" | "verify" | "offline";

interface DeviceStreamSubscription {
  readonly deviceId: string;
  readonly topic: "agentList";
  readonly loopCommand$: Command<void, [AgentListFrame]>;
}

// The subscription owns the Control lease, framing and initial request.
// Resuming it only replays the list request, never interactive input.
function createDeviceStreamLoop(
  { deviceId, topic, loopCommand$ }: DeviceStreamSubscription,
  owner: AbortSignal,
) {
  const phase$ = state<Phase>("offline");
  const reset$ = resetSignal();
  const read$ = command(async ({ set }, signal: AbortSignal) => {
    let failure: Phase = "disconnected";
    using _subscription = {
      [Symbol.dispose]() {
        if (!signal.aborted) {
          set(phase$, failure);
        }
      },
    };
    const response = await set(openBrowserStream$, deviceId, topic, signal);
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
        set(phase$, "live");
      }
    }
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
    detach(set(read$, set(reset$, owner)), Reason.Daemon, topic);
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
