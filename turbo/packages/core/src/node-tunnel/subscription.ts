import { NodePeerClosedError, NodeTunnelError } from "./session";

type SubscriptionService = "svc:agent:context" | "svc:resources";
type SubscriptionPhase = "opening" | "first_chunk" | "streaming";

// Match only complete rejection labels from okou-tunnel-wasm. Other
// transports can reject with arbitrary messages, including peer-supplied text.
const streamCauses = [
  "publication_withdrawn",
  "node_shutdown",
  "peer_closed",
  "peer_aborted",
  "timeout",
  "local_close",
  "connection_reset",
  "connection_lost",
  "stream_reset",
  "stream_stopped",
  "closed_stream",
  "zero_rtt_rejected",
  "local_reset",
] as const;
type StreamCause = (typeof streamCauses)[number] | "unknown";

function streamCause(phase: SubscriptionPhase, cause: unknown): StreamCause {
  // Opening includes reading the OPEN reply before writing the request.
  for (const kind of streamCauses) {
    if (cause === `iroh-wasm stream read error: ${kind}`) return kind;
    if (phase !== "opening") continue;
    if (cause === `iroh-wasm open_bi failed: ${kind}`) return kind;
    if (cause === `iroh-wasm stream write error: ${kind}`) return kind;
  }
  return "unknown";
}

function publisherClosed(service: SubscriptionService, cause?: StreamCause) {
  return (
    service === "svc:agent:context" &&
    (cause === "publication_withdrawn" || cause === "node_shutdown")
  );
}

export class NodeSubscriptionError extends Error {
  constructor(
    readonly diagnostics: {
      service: SubscriptionService;
      phase: SubscriptionPhase;
      owner_closed: boolean;
      opening_cause?: StreamCause;
      read_cause?: StreamCause;
    },
  ) {
    super("Node subscription failed");
    // The publisher can stop before the browser learns the Run ended.
    // Rejecting as an abort still lets the reader pause stale statistics.
    this.name =
      diagnostics.owner_closed ||
      publisherClosed(diagnostics.service, diagnostics.read_cause)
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
  function handleFailure(phase: SubscriptionPhase, cause: unknown) {
    // A local reset can also reject with a protocol error. Decide ownership
    // here, before releasing the session can trigger another cancellation.
    const ownerClosed = signal.aborted;
    let kind: StreamCause;
    if (cause instanceof NodePeerClosedError) {
      kind = cause.closeCause;
    } else if (!ownerClosed && cause instanceof NodeTunnelError) {
      throw cause;
    } else {
      kind = streamCause(phase, cause);
    }
    // The publisher can disappear between welcome and the first request.
    if (!ownerClosed && phase === "opening" && publisherClosed(service, kind)) {
      return null;
    }
    // Never attach the raw rejection to Sentry's linked Error.cause chain.
    throw new NodeSubscriptionError({
      service,
      phase,
      owner_closed: ownerClosed,
      ...(phase === "opening" ? { opening_cause: kind } : { read_cause: kind }),
    });
  }

  return {
    async open<T>(opening: Promise<T>) {
      try {
        return await opening;
      } catch (cause) {
        return handleFailure("opening", cause);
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
        handleFailure(phase, cause);
      } finally {
        reader.releaseLock();
        // Only an early exit by the consumer leaves a live stream to cancel.
        if (!ended) await body.cancel();
      }
    },
  };
}
