import { prepareTrickle } from "@okouai/core/node-tunnel/trickle";
import { rtcSignaling$ } from "./realtime.ts";
import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import type { TunnelStage } from "@okouai/core/node-tunnel/index";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import { command, computed, state } from "ccstate";
import { number, object, string, type infer as Infer } from "zod";
import { accept } from "../lib/accept.ts";
import { captureNodeResourceStartup } from "../lib/posthog.ts";
import { monotonicNow } from "../lib/time.ts";
import { locale$ } from "./locale.ts";
import { apiClient$ } from "./api-client.ts";
import { openTunnel$, acquireControl$ } from "./node-tunnel-transport.ts";
import { onDomEventFn, onRef, resetSignal, setLoop } from "./utils.ts";

const snapshot = object({
  link: object({
    transport: string(),
    colo: string().nullish(),
    country: string().nullish(),
  }),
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
  readonly traffic: readonly Traffic[];
};
function createViewer() {
  return state<
    { id: string; sample: ResourceSample | null | undefined } | undefined
  >(undefined);
}
const current$ = createViewer();

export const nodeResources$ = computed((get) => {
  return get(current$);
});

// The node emits one JSON data line per event. A frame can span network chunks.
async function* samples(body: ReadableStream<Uint8Array>) {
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

const readResources$ = command(
  async (
    { get, set },
    id: string,
    viewer$: ReturnType<typeof createViewer>,
    signal: AbortSignal,
  ) => {
    // All milestones share one origin. Preserve the first ICE connection even
    // when the browser subsequently reports both connected and completed.
    const started = monotonicNow();
    const stages: Partial<Record<TunnelStage, number>> = {};
    const stageTime = (stage: TunnelStage) => {
      stages[stage] ??= Math.round(monotonicNow() - started);
    };
    const control = await set(acquireControl$, id, stageTime, signal);
    signal.throwIfAborted();
    async function legacy(connectionId: string) {
      using rtc = prepareTrickle(get(rtcSignaling$), signal);
      const issued = await accept(
        get(apiClient$)(nodeTunnelContract).createTicket({
          query: {
            rtcSocket: globalThis.RTCPeerConnection ? "1" : undefined,
            wake: "resources",
            rtcSession: rtc?.session,
          },
          body: { connectionId, services: ["svc:resources"] },
          fetchOptions: { signal },
        }),
        [200, 400, 403, 404, 409, 503],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (issued.status !== 200) {
        return false;
      }
      const ticket = issued.body;
      const opened = await set(
        openTunnel$,
        connectionId,
        ticket,
        {
          services: ["svc:resources"],
          rtc,
          onStage: stageTime,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!("session" in opened)) {
        return opened.kind === "timeout" || opened.kind === "transport-error";
      }
      return {
        session: opened.session,
        ticket: ticket.ticket,
        bundled: !!ticket.grant,
        release() {
          opened.session.close("Resource subscription ended");
        },
      };
    }
    const transport = control
      ? { ...control, bundled: true }
      : await legacy(id);
    signal.throwIfAborted();
    if (typeof transport === "boolean") {
      return transport;
    }
    const authenticatedMs = Math.round(monotonicNow() - started);
    const { session, ticket, release: close } = transport;
    signal.addEventListener("abort", close, { once: true });
    const consume = async () => {
      signal.throwIfAborted();
      const result = await nodeTunnelFetch(session, "svc:resources", {
        method: "GET",
        path: "/v1/resources",
        ticket,
        headers: { Accept: "text/event-stream" },
        signal,
      });
      if (result.status !== 200) {
        return false;
      }
      let traffic: readonly Traffic[] = [];
      for await (const value of samples(result.body)) {
        signal.throwIfAborted();
        const at = monotonicNow();
        if (traffic.length === 0) {
          captureNodeResourceStartup({
            direct: control?.direct,
            stages,
            bundled: transport.bundled,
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
          id,
          sample: {
            ...value,
            traffic,
          },
        });
      }
      return true;
    };
    return consume().finally(() => {
      signal.removeEventListener("abort", close);
      close();
    });
  },
);

export function createResourceMonitor(viewer$ = createViewer()) {
  const resetViewer$ = resetSignal();
  const mountResources$ = onRef(
    command(({ get, set }, element: HTMLElement, parent: AbortSignal) => {
      const id = element.dataset.connectionId;
      if (!id) {
        return;
      }
      const follow = () => {
        const signal = set(resetViewer$, parent);
        set(viewer$, { id, sample: undefined });
        if (document.hidden) {
          return;
        }
        setLoop(
          async () => {
            const [read] = await Promise.allSettled([
              set(readResources$, id, viewer$, signal),
            ]);
            signal.throwIfAborted();

            set(viewer$, { id, sample: null });
            return read.status === "fulfilled" && !read.value;
          },
          5000,
          signal,
        );
      };
      parent.addEventListener(
        "abort",
        () => {
          if (get(viewer$)?.id === id) {
            set(viewer$, undefined);
          }
        },
        { once: true },
      );
      document.addEventListener("visibilitychange", onDomEventFn(follow), {
        signal: parent,
      });
      follow();
    }),
  );

  // A stream updates throughput continuously. Only the edge and locale affect its name.
  const relayColo$ = computed((get) => {
    const link = get(viewer$)?.sample?.link;
    return link?.transport === "Relay" ? link.colo : null;
  });
  const relayCity$ = computed(async (get) => {
    const colo = get(relayColo$);
    if (!colo || !/^[A-Z]{3}$/.test(colo)) {
      return null;
    }
    const result = await accept(
      get(apiClient$)(nodeTunnelContract).relayCity({
        query: { colo, locale: get(locale$) },
      }),
      [200],
      undefined,
      { showErrorToast: false },
    );
    return result.body.city;
  });
  return {
    relayCity$,
    mountResources$,
    sample$: computed((get) => {
      return get(viewer$)?.sample;
    }),
  };
}
export const { mountResources$, relayCity$ } = createResourceMonitor(current$);
export function usedPercent(available: number, total: number) {
  return Math.round(100 * (Math.max(0, total - available) / total));
}
