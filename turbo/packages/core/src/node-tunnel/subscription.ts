import { NodeTransportClosedError, NodeTunnelError } from "./session";
import { wasmCause, wasmStreamCause, type WasmCause } from "./wasm-error";

type SubscriptionService = "svc:agent:context" | "svc:resources";
type SubscriptionPhase = "opening" | "first_chunk" | "streaming";

type StreamCause = WasmCause | "unknown";

function streamCause(phase: SubscriptionPhase, cause: unknown): StreamCause {
  // Opening includes reading the OPEN reply before writing the request.
  if (phase === "opening") {
    return (
      wasmStreamCause(cause) ?? wasmCause("open_bi failed", cause) ?? "unknown"
    );
  }
  return wasmCause("stream read error", cause) ?? "unknown";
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
    // The viewer can resume on demand after publisher teardown or a midstream
    // timeout. Rejecting as an abort still lets it clear stale statistics.
    const cause = diagnostics.opening_cause ?? diagnostics.read_cause;
    const expectedInterruption =
      diagnostics.service === "svc:agent:context" &&
      (cause === "publication_withdrawn" ||
        cause === "node_shutdown" ||
        (diagnostics.phase === "streaming" &&
          diagnostics.read_cause === "timeout"));
    this.name =
      diagnostics.owner_closed || expectedInterruption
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
    let kind: StreamCause;
    if (cause instanceof NodeTransportClosedError) {
      kind = cause.closeCause;
    } else if (!ownerClosed && cause instanceof NodeTunnelError) {
      return cause;
    } else {
      kind = streamCause(phase, cause);
    }
    // Never attach the raw rejection to Sentry's linked Error.cause chain.
    return new NodeSubscriptionError({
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
