import { NodeTunnelError } from "./session";

type SubscriptionService = "svc:agent:context" | "svc:resources";
type SubscriptionPhase = "opening" | "first_chunk" | "streaming";

// Match only complete readChunk rejections from okou-tunnel-wasm. Other
// transports can reject with arbitrary messages, including peer-supplied text.
const readCauses = [
  "publication_withdrawn",
  "node_shutdown",
  "peer_closed",
  "timeout",
  "local_close",
  "connection_reset",
  "connection_lost",
  "stream_reset",
  "closed_stream",
  "zero_rtt_rejected",
  "local_reset",
] as const;

export class NodeSubscriptionError extends Error {
  constructor(
    readonly diagnostics: {
      service: SubscriptionService;
      phase: SubscriptionPhase;
      owner_closed: boolean;
      read_cause?: (typeof readCauses)[number] | "unknown";
    },
    options?: ErrorOptions,
  ) {
    super("Node subscription failed", options);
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
    const diagnostics = { service, phase, owner_closed: ownerClosed };
    if (phase === "opening") {
      return new NodeSubscriptionError(diagnostics, { cause });
    }
    // Keep raw read errors out of Sentry's linked Error.cause chain too.
    const readCause = readCauses.find((kind) => {
      return cause === `iroh-wasm stream read error: ${kind}`;
    });
    return new NodeSubscriptionError({
      ...diagnostics,
      read_cause: readCause ?? "unknown",
    });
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

/** A stalled live stream can resume on demand. Failure to start it still rejects. */
export async function consumeAgentContext(
  opening: Promise<ReadableStream<Uint8Array>>,
  signal: AbortSignal,
  receive: (chunk: Uint8Array) => void,
): Promise<"ended" | "timed-out"> {
  const subscription = createNodeSubscription("svc:agent:context", signal);
  const body = await subscription.open(opening);
  signal.throwIfAborted();
  try {
    for await (const chunk of subscription.read(body)) {
      signal.throwIfAborted();
      receive(chunk);
    }
    return "ended";
  } catch (error) {
    if (
      error instanceof NodeSubscriptionError &&
      !error.diagnostics.owner_closed &&
      error.diagnostics.phase === "streaming" &&
      error.diagnostics.read_cause === "timeout"
    ) {
      return "timed-out";
    }
    throw error;
  }
}
