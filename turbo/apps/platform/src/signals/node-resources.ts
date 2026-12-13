import { nodeTunnelContract } from "@okouai/api-contracts/client/node-tunnel";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import { command, computed, state } from "ccstate";
import { number, object, string, type infer as Infer } from "zod";
import { accept } from "../lib/accept.ts";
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
type ResourceSample = Infer<typeof snapshot> & {
  readonly latency: number | null;
};
const current$ = state<
  { id: string; sample: ResourceSample | null } | undefined
>(undefined);

export const nodeResources$ = computed((get) => {
  return get(current$);
});

// The node emits one JSON data line per event. A frame can span network chunks.
async function* samples(body: ReadableStream<Uint8Array>) {
  const decoder = new TextDecoder();
  let pending = "";
  for await (const value of body) {
    pending += decoder.decode(value, { stream: true });
    if (pending.length > 65_536) {
      throw new Error("Oversized node resource event");
    }
    const events = pending.split("\n\n");
    pending = events.pop() ?? "";
    for (const event of events) {
      if (event.startsWith("data: ")) {
        yield snapshot.parse(JSON.parse(event.slice(6)));
      }
    }
  }
}

const readResources$ = command(
  async ({ get, set }, id: string, signal: AbortSignal) => {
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
      for await (const value of samples(result.body)) {
        signal.throwIfAborted();
        const [ping] = await Promise.allSettled([session.ping()]);
        signal.throwIfAborted();
        set(current$, {
          id,
          sample: {
            ...value,
            latency:
              ping.status === "fulfilled" ? Math.round(ping.value) : null,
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

const resetViewer$ = resetSignal();
export const mountResources$ = onRef(
  command(({ set }, element: HTMLElement, parent: AbortSignal) => {
    const id = element.dataset.connectionId;
    if (!id) {
      return;
    }
    const follow = () => {
      const signal = set(resetViewer$, parent);
      set(current$, undefined);
      if (document.hidden) {
        return;
      }
      setLoop(
        async () => {
          const [read] = await Promise.allSettled([
            set(readResources$, id, signal),
          ]);
          signal.throwIfAborted();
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
        set(current$, undefined);
      },
      { once: true },
    );
    document.addEventListener("visibilitychange", onDomEventFn(follow), {
      signal: parent,
    });
    follow();
  }),
);
