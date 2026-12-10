import type { Readable, Writable } from "node:stream";
import type { PipeStream } from "./connection";

/**
 * Forwards a local readable into a pipe stream. Awaiting each write applies
 * the peer's window as backpressure on the local source.
 */
export async function pumpToStream(
  readable: Readable,
  stream: PipeStream,
  options: {
    readonly end: boolean;
    readonly onBytes?: (bytes: number) => void;
  } = { end: true },
): Promise<void> {
  // Keep the readable alive when it ends: for a socket, destroying it would
  // also cut the direction that is still sending (TCP half-close).
  for await (const chunk of readable.iterator({ destroyOnReturn: false })) {
    if (stream.closed) return;
    const bytes =
      chunk instanceof Uint8Array
        ? chunk
        : new TextEncoder().encode(String(chunk));
    options.onBytes?.(bytes.byteLength);
    await stream.write(bytes);
  }
  if (options.end) stream.end();
}

/**
 * Delivers received DATA to a local writable and releases window only after
 * the bytes have been flushed out of the local buffer.
 */
export function deliverTo(
  writable: Writable,
  stream: PipeStream,
): (chunk: Uint8Array) => void {
  return (chunk) => {
    const bytes = chunk.byteLength;
    writable.write(chunk, () => {
      stream.consumed(bytes);
    });
  };
}
