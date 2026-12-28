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

it.each([false, true])(
  "classifies a first read rejected by WASM with owner closed = %s",
  async (closed) => {
    const owner = new AbortController();
    const cause = "iroh-wasm stream read error: connection lost";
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
      },
      cause,
    });
    expect(body.locked).toBe(false);
  },
);
