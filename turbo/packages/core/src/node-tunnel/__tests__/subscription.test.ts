import { expect, it } from "vitest";
import { createNodeSubscription } from "../subscription";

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
