import type { NodeTunnelStream } from "./session";

function exactReader(next: () => Promise<Uint8Array>) {
  let pending: Uint8Array = new Uint8Array();
  return async function read(size: number) {
    const result = new Uint8Array(size);
    let offset = 0;
    while (offset < size) {
      if (!pending.length) {
        pending = await next();
        if (!pending.length) throw new Error("Desktop stream closed");
      }
      const n = Math.min(size - offset, pending.length);
      result.set(pending.subarray(0, n), offset);
      pending = pending.subarray(n);
      offset += n;
    }
    return result;
  };
}

export function interactiveChannel(stream: NodeTunnelStream) {
  const reader = stream.readable.getReader();
  const writer = stream.writable.getWriter();
  const next = async () => {
    const chunk = await reader.read();
    if (chunk.done) throw new Error("Interactive stream closed");
    return chunk.value;
  };
  let sent = 0;
  let received = 0;
  const read = exactReader(next);
  return {
    get sent() {
      return sent;
    },
    get received() {
      return received;
    },
    async read(size: number) {
      const bytes = await read(size);
      received += bytes.byteLength;
      return bytes;
    },
    async write(bytes: Uint8Array<ArrayBuffer>) {
      await writer.write(bytes);
      sent += bytes.byteLength;
    },
  };
}
