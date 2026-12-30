import { expect, it } from "vitest";
import { consumeAgentContext, createNodeSubscription } from "../subscription";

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

it.each([false, true])(
  "classifies a first read rejected by WASM with owner closed = %s",
  async (closed) => {
    const owner = new AbortController();
    const cause = "iroh-wasm stream read error: timeout";
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        if (closed) {
          owner.abort();
        }
        controller.error(cause);
      },
    });
    const subscription = createNodeSubscription("svc:resources", owner.signal);
    const chunks = subscription.read(body);
    await expect(chunks.next()).rejects.toMatchObject({
      name: closed ? "AbortError" : "NodeSubscriptionError",
      diagnostics: {
        service: "svc:resources",
        phase: "first_chunk",
        owner_closed: closed,
        read_cause: "timeout",
      },
    });
    expect(body.locked).toBe(false);
  },
);

it("reports a diagnostics timeout before the first chunk", async () => {
  const { signal } = new AbortController();
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.error("iroh-wasm stream read error: timeout");
    },
  });
  await expect(
    consumeAgentContext(Promise.resolve(body), signal, () => {
      throw new Error("Unexpected diagnostics chunk");
    }),
  ).rejects.toMatchObject({
    name: "NodeSubscriptionError",
    diagnostics: { phase: "first_chunk", read_cause: "timeout" },
  });
});

it("preserves owner cancellation when the next diagnostics read times out", async () => {
  const owner = new AbortController();
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(Uint8Array.of(1));
    },
    pull(controller) {
      controller.error("iroh-wasm stream read error: timeout");
    },
  });
  await expect(
    consumeAgentContext(Promise.resolve(body), owner.signal, () => {
      owner.abort();
    }),
  ).rejects.toMatchObject({
    name: "AbortError",
    diagnostics: { phase: "streaming", owner_closed: true },
  });
});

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
