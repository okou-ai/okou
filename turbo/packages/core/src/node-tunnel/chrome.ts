import { array, boolean, number, object, string, uuid } from "zod";
import type { NodeTunnelSession, NodeTunnelStream } from "./session";

const profileList = array(
  object({
    profileId: uuid(),
    name: string().max(80),
    version: string().max(80),
    active: number().int().nonnegative(),
    compatible: boolean(),
  }),
).max(32);

// A request owns its next response. Never read past a frame, replay a write
// on disconnect, or allocate based on an unchecked remote length.
export function chromeChannel(stream: NodeTunnelStream) {
  const reader = stream.readable.getReader();
  const writer = stream.writable.getWriter();
  let pending: Uint8Array = new Uint8Array();
  async function read(size: number) {
    const bytes = new Uint8Array(size);
    let offset = 0;
    while (offset < size) {
      if (!pending.length) {
        const part = await reader.read();
        if (part.done) throw new Error("Chrome session ended");
        pending = part.value;
      }
      const length = Math.min(size - offset, pending.length);
      bytes.set(pending.subarray(0, length), offset);
      pending = pending.subarray(length);
      offset += length;
    }
    return bytes;
  }
  return {
    closed: reader.closed.catch(() => {
      return undefined;
    }),
    async exchange(message?: unknown): Promise<unknown> {
      if (message !== undefined) {
        const body = new TextEncoder().encode(JSON.stringify(message));
        if (body.length > 65536) throw new Error("Chrome command too large");
        const frame = new Uint8Array(body.length + 4);
        new DataView(frame.buffer).setUint32(0, body.length);
        frame.set(body, 4);
        await writer.write(frame);
      }
      const size = new DataView((await read(4)).buffer).getUint32(0);
      if (size > 1048576) throw new Error("Chrome response too large");
      return JSON.parse(new TextDecoder().decode(await read(size)));
    },
    close() {
      stream.reset("cancelled", "Chrome session finished");
    },
  };
}

export async function readChromeProfiles(
  session: NodeTunnelSession,
  signal: AbortSignal,
) {
  const stream = await session.openStream("svc:chrome-profiles", { signal });
  const channel = chromeChannel(stream);
  const cancel = () => {
    channel.close();
  };
  signal.addEventListener("abort", cancel, { once: true });
  try {
    signal.throwIfAborted();
    return profileList.parse(await channel.exchange());
  } finally {
    signal.removeEventListener("abort", cancel);
    channel.close();
  }
}
