import { expect, it } from "vitest";
import { createNodeSubscription } from "../subscription";

it("reads diagnostics without native stream iteration and cancels on early exit", async () => {
  const frame = Uint8Array.of(1, 2);
  let cancelled = false;
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(frame);
    },
    cancel() {
      cancelled = true;
    },
  });
  // Safari 18.2 supports getReader() but lacks the stream's async iterator.
  Object.defineProperty(body, Symbol.asyncIterator, { value: undefined });
  const { signal } = new AbortController();
  const subscription = createNodeSubscription("svc:agent:context", signal);
  const chunks = subscription.read(body);
  await expect(chunks.next()).resolves.toEqual({ done: false, value: frame });
  await chunks.return();
  expect(cancelled).toBe(true);
  expect(body.locked).toBe(false);
});

it.each([
  ["iroh-wasm open_bi failed: peer_aborted", "peer_aborted"],
  ["iroh-wasm stream write error: stream_stopped", "stream_stopped"],
  ["iroh-wasm stream read error: peer_closed", "peer_closed"],
  ["iroh-wasm open_bi failed: node_shutdown: private detail", "unknown"],
  [new Error("private peer reason"), "unknown"],
])(
  "keeps only a safe category for opening failure %s",
  async (reason, expected) => {
    const { signal } = new AbortController();
    const subscription = createNodeSubscription("svc:agent:context", signal);
    const failure = subscription.open(Promise.reject(reason));
    await expect(failure).rejects.toMatchObject({
      name: "NodeSubscriptionError",
      diagnostics: { phase: "opening", opening_cause: expected },
    });
    await expect(failure).rejects.not.toHaveProperty("cause");
  },
);

it("distinguishes publisher shutdown from cancellation and resource failures", async () => {
  const owner = new AbortController();
  const agent = createNodeSubscription("svc:agent:context", owner.signal);
  const resources = createNodeSubscription("svc:resources", owner.signal);
  const reason = "iroh-wasm stream write error: node_shutdown";
  await expect(agent.open(Promise.reject(reason))).rejects.toMatchObject({
    name: "AbortError",
    diagnostics: { owner_closed: false, opening_cause: "node_shutdown" },
  });
  await expect(resources.open(Promise.reject(reason))).rejects.toMatchObject({
    name: "NodeSubscriptionError",
    diagnostics: { opening_cause: "node_shutdown" },
  });
  owner.abort();
  await expect(agent.open(Promise.reject(reason))).rejects.toMatchObject({
    name: "AbortError",
    diagnostics: { owner_closed: true, opening_cause: "node_shutdown" },
  });
});

it.each([
  ["svc:agent:context", "first_chunk", "timeout", false],
  ["svc:resources", "first_chunk", "timeout", false],
  ["svc:resources", "first_chunk", "timeout", true],
  ["svc:resources", "first_chunk", "node_shutdown", false],
  ["svc:resources", "streaming", "timeout", false],
] as const)(
  "classifies %s read during %s with %s and owner closed = %s",
  async (service, phase, cause, closed) => {
    const owner = new AbortController();
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        if (phase === "streaming") controller.enqueue(Uint8Array.of(1));
      },
      pull(controller) {
        if (closed) {
          owner.abort();
        }
        controller.error(`iroh-wasm stream read error: ${cause}`);
      },
    });
    const subscription = createNodeSubscription(service, owner.signal);
    const chunks = subscription.read(body);
    if (phase === "streaming") await chunks.next();
    await expect(chunks.next()).rejects.toMatchObject({
      name: closed ? "AbortError" : "NodeSubscriptionError",
      diagnostics: {
        service,
        phase,
        owner_closed: closed,
        read_cause: cause,
      },
    });
    expect(body.locked).toBe(false);
  },
);

it("does not attach a peer's error chain to a failed subscription", async () => {
  const { signal } = new AbortController();
  const subscription = createNodeSubscription("svc:agent:context", signal);
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(Uint8Array.of(1));
    },
    pull(controller) {
      controller.error(new Error("private peer reason"));
    },
  });
  const chunks = subscription.read(body);
  await chunks.next();
  const failure = chunks.next();
  await expect(failure).rejects.toMatchObject({
    name: "NodeSubscriptionError",
    diagnostics: { phase: "streaming", read_cause: "unknown" },
  });
  await expect(failure).rejects.not.toHaveProperty("cause");
});
