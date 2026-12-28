import { NodeTunnelError } from "./session";

type SubscriptionService = "svc:agent:context" | "svc:resources";
type SubscriptionPhase = "opening" | "first_chunk" | "streaming";

export class NodeSubscriptionError extends Error {
  constructor(
    readonly diagnostics: {
      service: SubscriptionService;
      phase: SubscriptionPhase;
      owner_closed: boolean;
    },
    cause: unknown,
  ) {
    super("Node subscription failed", { cause });
    this.name = diagnostics.owner_closed
      ? "AbortError"
      : "NodeSubscriptionError";
  }
}

// The same transport read can fail while waiting for OPEN, the HTTP response
// head or a body chunk. Keep protocol refusals and frame parsing distinct.
export function createNodeSubscription(
  service: SubscriptionService,
  signal: AbortSignal,
) {
  function failure(phase: SubscriptionPhase, cause: unknown) {
    // A local reset can also reject with a protocol error. Decide ownership
    // here, before releasing the session can trigger another cancellation.
    const ownerClosed = signal.aborted;
    if (!ownerClosed && cause instanceof NodeTunnelError) {
      return cause;
    }
    return new NodeSubscriptionError(
      { service, phase, owner_closed: ownerClosed },
      cause,
    );
  }

  return {
    async open<T>(opening: Promise<T>) {
      try {
        return await opening;
      } catch (cause) {
        throw failure("opening", cause);
      }
    },
    async *read(body: ReadableStream<Uint8Array>) {
      const reader = body.getReader();
      let phase: SubscriptionPhase = "first_chunk";
      let ended = false;
      try {
        for (;;) {
          const chunk = await reader.read();
          if (chunk.done) {
            ended = true;
            return;
          }
          yield chunk.value;
          phase = "streaming";
        }
      } catch (cause) {
        ended = true;
        throw failure(phase, cause);
      } finally {
        reader.releaseLock();
        // Only an early exit by the consumer leaves a live stream to cancel.
        if (!ended) await body.cancel();
      }
    },
  };
}
