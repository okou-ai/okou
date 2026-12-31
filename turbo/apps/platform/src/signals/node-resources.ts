import type { IrohSessionStats } from "@okouai/core/node-tunnel/session";
import { LocalBridgeResponseError } from "@okouai/core/node-tunnel/v3/loopback";
import { openResourceStream } from "@okouai/core/node-tunnel/resources";
import { command, computed, state, type State } from "ccstate";
import { number, object, string, type infer as Infer } from "zod";

import { captureNodeResourceStartup } from "../lib/posthog.ts";
import { captureSentryLogError } from "../lib/sentry.ts";
import { monotonicNow } from "../lib/time.ts";

import { tryAcquireControl$, ControlRefused } from "./node-tunnel-transport.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "./remote-device-directory.ts";
import { onDomEventFn, resetSignal, setLoop } from "./utils.ts";

const snapshot = object({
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
export type ResourceSample = Infer<typeof snapshot> & {
  readonly stale?: boolean;
  readonly network: IrohSessionStats | undefined;
  readonly traffic: readonly Traffic[];
};
type ResourceReading = ResourceSample | null | undefined;

// The node emits one JSON data line per event. A frame can span network chunks.
async function* samples(body: AsyncIterable<Uint8Array>) {
  const decoder = new TextDecoder();
  let pending = "";
  let last: Infer<typeof snapshot> | undefined;
  for await (const value of body) {
    pending += decoder.decode(value, { stream: true });
    if (pending.length > 65_536) {
      throw new Error("Oversized node resource event");
    }
    const events = pending.split("\n\n");
    pending = events.pop() ?? "";
    for (const event of events) {
      if (event.startsWith("data: ")) {
        last = snapshot.parse(JSON.parse(event.slice(6)));
        yield last;
      } else if (event === ": keepalive" && last) {
        // The node emits this instead of repeating an identical sample.
        yield last;
      }
    }
  }
}

function stopAfterBridgeFailure(error: LocalBridgeResponseError) {
  // Opening or revealing the dashboard starts a fresh attempt.
  captureSentryLogError("NodeResources", [error]);
  return true;
}

const readResources$ = command(
  async (
    { set },
    id: string,
    sample$: State<ResourceReading>,
    signal: AbortSignal,
  ) => {
    const started = monotonicNow();
    const control = await set(tryAcquireControl$, id, signal);
    signal.throwIfAborted();
    if (control.kind === "error") {
      if (control.error instanceof LocalBridgeResponseError) {
        return stopAfterBridgeFailure(control.error);
      }
      return control.error instanceof ControlRefused;
    }
    const authenticatedMs = Math.round(monotonicNow() - started);
    const { session, release } = control.lease;
    const consume = async () => {
      signal.throwIfAborted();
      const stream = await openResourceStream(session, signal);
      signal.throwIfAborted();
      if (stream instanceof LocalBridgeResponseError) {
        return stopAfterBridgeFailure(stream);
      }
      if (!stream) {
        return true;
      }
      let traffic: readonly Traffic[] = [];
      for await (const value of samples(stream)) {
        signal.throwIfAborted();
        const at = monotonicNow();
        if (traffic.length === 0) {
          captureNodeResourceStartup({
            direct: session.welcome.transportPath === "direct",
            authenticatedMs,
            firstDataMs: Math.round(at - started),
          });
        }
        traffic = [
          ...traffic.slice(-29).filter((point) => {
            return at - point.at < 30_000;
          }),
          {
            at,
            tx: value.tx,
            rx: value.rx,
          },
        ];

        set(sample$, {
          ...value,
          network: session.networkStats?.(),
          traffic,
        });
      }
      // EOF ends this subscription. Reconnect on the next loop round.
      return false;
    };
    return consume().finally(release);
  },
);

export function createResourceMonitor() {
  const sample$ = state<ResourceReading>(undefined);
  const resetStream$ = resetSignal();
  const watch$ = command(
    ({ set }, id: string | undefined, owner: AbortSignal) => {
      const signal = set(resetStream$, owner);
      if (!id) {
        set(sample$, undefined);
        return;
      }
      if (document.hidden) {
        return;
      }
      setLoop(
        () => {
          return set(readResources$, id, sample$, signal).finally(() => {
            if (!signal.aborted) {
              set(sample$, (last) => {
                return last ? { ...last, stale: true } : null;
              });
            }
          });
        },
        5000,
        signal,
      );
    },
  );

  return {
    watch$,
    start$: command(async ({ get, set }, id: string, signal: AbortSignal) => {
      const devices = await get(remoteDeviceDirectory$);
      signal.throwIfAborted();
      if (terminalDevice(devices, id).device?.supportsResources) {
        const follow = () => {
          set(watch$, id, signal);
        };
        signal.addEventListener(
          "abort",
          () => {
            set(sample$, undefined);
          },
          { once: true },
        );
        document.addEventListener("visibilitychange", onDomEventFn(follow), {
          signal,
        });
        follow();
      }
    }),
    sample$: computed((get) => {
      return get(sample$);
    }),
  };
}

export function usedPercent(available: number, total: number) {
  return Math.round(100 * (Math.max(0, total - available) / total));
}
