import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import { command, computed, state } from "ccstate";
import pLimit from "p-limit";
import { number, object, string, type infer as Infer } from "zod";
import { accept } from "../lib/accept.ts";
import { monotonicNow } from "../lib/time.ts";
import { apiClient$ } from "./api-client.ts";
import { openTunnel$ } from "./node-tunnel-transport.ts";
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
  readonly latency: number | null;
};
const current$ = state<
  { id: string; sample: ResourceSample | null | undefined } | undefined
>(undefined);

export const nodeResources$ = computed((get) => {
  return get(current$);
});

type Usage = Pick<
  ResourceSample,
  "cpuIdle" | "memoryAvailable" | "memoryTotal"
>;
const summaries$ = state<ReadonlyMap<string, Usage | null | undefined>>(
  new Map(),
);
export const resourceSummaries$ = computed((get) => {
  return get(summaries$);
});

const updateSummary$ = command(
  ({ get, set }, id: string, sample: Usage | null | undefined) => {
    const next = new Map(get(summaries$));
    if (sample === undefined) {
      next.delete(id);
    } else if (sample === null) {
      next.set(id, null);
    } else {
      const { cpuIdle, memoryAvailable, memoryTotal } = sample;
      const last = next.get(id);
      if (
        last &&
        last.cpuIdle === cpuIdle &&
        last.memoryAvailable === memoryAvailable &&
        last.memoryTotal === memoryTotal
      ) {
        return;
      }
      next.set(id, { cpuIdle, memoryAvailable, memoryTotal });
    }
    set(summaries$, next);
  },
);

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
    mode: "summary" | "preview" | "card",
    signal: AbortSignal,
  ) => {
    const issued = await accept(
      get(apiClient$)(nodeTunnelContract).createTicket({
        body: { connectionId: id, services: ["svc:resources"] },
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
      id,
      ticket,
      { localPort: ticket.localPort, services: ["svc:resources"] },
      signal,
    );
    signal.throwIfAborted();
    if (!("session" in opened)) {
      return opened.kind === "timeout" || opened.kind === "transport-error";
    }
    const { session } = opened;
    const close = () => {
      session.close("Resource subscription ended");
    };
    signal.addEventListener("abort", close, { once: true });
    const consume = async () => {
      signal.throwIfAborted();
      const result = await nodeTunnelFetch(session, "svc:resources", {
        method: "GET",
        path: "/v1/resources",
        ticket: ticket.ticket,
        headers: { Accept: "text/event-stream" },
        signal,
      });
      if (result.status !== 200) {
        return false;
      }
      let traffic: readonly Traffic[] = [];
      for await (const value of samples(result.body)) {
        signal.throwIfAborted();
        if (mode === "summary") {
          return value;
        }
        if (mode === "preview") {
          const at = monotonicNow();
          traffic = [
            ...traffic.slice(-29).filter((point) => {
              return at - point.at < 30_000;
            }),
            { at, tx: value.tx, rx: value.rx },
          ];
        }
        const [ping] =
          mode === "card" ? await Promise.allSettled([session.ping()]) : [];
        signal.throwIfAborted();
        if (get(summaries$).has(id)) {
          set(updateSummary$, id, value);
        }
        set(current$, {
          id,
          sample: {
            ...value,
            traffic,
            latency:
              ping?.status === "fulfilled" ? Math.round(ping.value) : null,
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

// Bound simultaneous tunnel handshakes. A list row reads one frame without
// pinging the node or keeping a live subscription between refreshes.
const limitSummaries$ = computed(() => {
  return pLimit(3);
});

export const mountResourceSummary$ = onRef(
  command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
    const id = element.dataset.connectionId;
    if (!id) {
      return;
    }
    const limit = get(limitSummaries$);
    // Register before the first read so an immediately opened preview can
    // publish its live values even while the snapshot is still queued.
    set(summaries$, new Map(get(summaries$)).set(id, undefined));
    signal.addEventListener(
      "abort",
      () => {
        set(updateSummary$, id, undefined);
      },
      { once: true },
    );
    setLoop(
      async () => {
        await limit(async () => {
          signal.throwIfAborted();
          if (document.hidden || get(current$)?.id === id) {
            return;
          }
          const previous = get(summaries$).get(id);
          const request = AbortSignal.any([
            signal,
            AbortSignal.timeout(15_000),
          ]);
          const [read] = await Promise.allSettled([
            set(readResources$, id, "summary", request),
          ]);
          signal.throwIfAborted();
          // A live preview may have opened and closed during the handshake.
          if (
            get(current$)?.id !== id &&
            get(summaries$).get(id) === previous
          ) {
            set(
              updateSummary$,
              id,
              read.status === "fulfilled" && typeof read.value === "object"
                ? read.value
                : null,
            );
          }
        });
        return false;
      },
      30_000,
      signal,
      { testIntervalMs: 30_000 },
    );
  }),
);

const resetViewer$ = resetSignal();
export const mountResources$ = onRef(
  command(({ get, set }, element: HTMLElement, parent: AbortSignal) => {
    const id = element.dataset.connectionId;
    if (!id) {
      return;
    }
    const mode = element.dataset.preview === "true" ? "preview" : "card";
    const follow = () => {
      const signal = set(resetViewer$, parent);
      set(current$, { id, sample: undefined });
      if (document.hidden) {
        return;
      }
      setLoop(
        async () => {
          const [read] = await Promise.allSettled([
            set(readResources$, id, mode, signal),
          ]);
          signal.throwIfAborted();
          if (get(summaries$).has(id)) {
            set(updateSummary$, id, null);
          }
          set(current$, { id, sample: null });
          return read.status === "fulfilled" && !read.value;
        },
        5000,
        signal,
      );
    };
    parent.addEventListener(
      "abort",
      () => {
        if (get(current$)?.id === id) {
          set(current$, undefined);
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
