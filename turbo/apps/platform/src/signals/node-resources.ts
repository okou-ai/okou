import type { IrohSessionStats } from "@okouai/core/node-tunnel/session";
import { LocalBridgeResponseError } from "@okouai/core/node-tunnel/v3/loopback";
import { openResourceStream } from "@okouai/core/node-tunnel/resources";
import { createNodeSubscription } from "@okouai/core/node-tunnel/subscription";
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
  readonly network: IrohSessionStats | undefined;
  readonly traffic: readonly Traffic[];
};
type ResourceViewer = ResourceSample | null | undefined;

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
    viewer$: State<ResourceViewer>,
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
      const subscription = createNodeSubscription("svc:resources", signal);
      const stream = await subscription.open(
        openResourceStream(session, signal),
      );
      signal.throwIfAborted();
      if (stream instanceof LocalBridgeResponseError) {
        return stopAfterBridgeFailure(stream);
      }
      if (!stream) {
        return true;
      }
      let traffic: readonly Traffic[] = [];
      for await (const value of samples(subscription.read(stream))) {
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

        set(viewer$, {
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

export function createResourceMonitor(location: "sidebar" | "standalone") {
  const viewer$ = state<ResourceViewer>(undefined);
  const resetViewer$ = resetSignal();
  const start$ = command(
    async ({ get, set }, connectionId: string, parent: AbortSignal) => {
      const devices = await get(remoteDeviceDirectory$);
      parent.throwIfAborted();
      const { device } = terminalDevice(devices, connectionId);
      if (!device?.supportsResources) {
        return;
      }
      const id = location === "sidebar" ? device.id : connectionId;
      const follow = () => {
        const signal = set(resetViewer$, parent);
        set(viewer$, undefined);
        if (document.hidden) {
          return;
        }
        setLoop(
          () => {
            return set(readResources$, id, viewer$, signal).finally(() => {
              signal.throwIfAborted();
              set(viewer$, null);
            });
          },
          5000,
          signal,
        );
      };
      parent.addEventListener(
        "abort",
        () => {
          set(viewer$, undefined);
        },
        { once: true },
      );
      document.addEventListener("visibilitychange", onDomEventFn(follow), {
        signal: parent,
      });
      follow();
    },
  );

  return {
    start$,
    sample$: computed((get) => {
      return get(viewer$);
    }),
  };
}

export function usedPercent(available: number, total: number) {
  return Math.round(100 * (Math.max(0, total - available) / total));
}
