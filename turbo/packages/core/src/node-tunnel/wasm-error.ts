// Accept only complete rejection and close labels from okou-tunnel-wasm.
// Other transports can return arbitrary strings, including peer-supplied text.
const causes = [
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

export type WasmCause = (typeof causes)[number];

export function wasmCause(
  operation:
    | "connection closed"
    | "open_bi failed"
    | "stream read error"
    | "stream write error",
  reason: unknown,
) {
  return causes.find((kind) => {
    return reason === `iroh-wasm ${operation}: ${kind}`;
  });
}

// A read that resets a pending write can surface through either callback.
export function wasmStreamCause(reason: unknown) {
  return (
    wasmCause("stream read error", reason) ??
    wasmCause("stream write error", reason)
  );
}
