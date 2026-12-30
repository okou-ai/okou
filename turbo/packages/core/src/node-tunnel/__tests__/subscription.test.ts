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
  { cause: "timeout", closed: false },
  { cause: "timeout", closed: true },
  { cause: "node_shutdown", closed: false },
])(
  "classifies a resource read rejected with $cause and owner closed = $closed",
  async ({ cause, closed }) => {
    const owner = new AbortController();
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        if (closed) {
          owner.abort();
        }
        controller.error(`iroh-wasm stream read error: ${cause}`);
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
