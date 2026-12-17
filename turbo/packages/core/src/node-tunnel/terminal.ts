import {
  int,
  object,
  record,
  literal,
  boolean,
  array,
  uuid,
  string,
  discriminatedUnion,
} from "zod";
import { secureDesktopStream } from "./browser";
import type { NodeTunnelStream } from "./session";

const size = { cols: int().min(2).max(400), rows: int().min(2).max(160) };
const event = discriminatedUnion("type", [
  object({
    type: literal("list"),
    ids: array(uuid()),
    titles: record(uuid(), string()).optional(),
  }),
  object({ type: literal("snapshot"), id: uuid(), ...size }),
  object({ type: literal("size"), ...size }),
  object({ type: literal("output"), data: string() }),
  object({ type: literal("control"), control: boolean() }),
  object({ type: literal("ended"), id: uuid() }),
  object({ type: literal("detached") }),
  object({ type: literal("unavailable") }),
]);

export type TerminalAction =
  | { type: "list" }
  | { type: "create"; cwd?: string }
  | { type: "attach" | "take" | "end"; id: string };
type Request =
  | TerminalAction
  | { type: "input"; id: string; data: string }
  | { type: "resize"; id: string; cols: number; rows: number };

export async function terminalChannel(
  stream: NodeTunnelStream,
  pairingKey: string,
) {
  const secure = await secureDesktopStream(
    stream,
    pairingKey,
    "okou-terminal-v1",
  );
  const encoder = new TextEncoder();
  const decoder = new TextDecoder();
  let pending = new Uint8Array();
  async function read(length: number) {
    if (length > 65536) throw new Error("Oversized terminal frame");
    const result = new Uint8Array(length);
    let offset = 0;
    while (offset < length) {
      if (!pending.length) {
        pending = new Uint8Array(await secure.receive());
        if (!pending.length) throw new Error("Terminal closed");
      }
      const n = Math.min(length - offset, pending.length);
      result.set(pending.subarray(0, n), offset);
      pending = pending.subarray(n);
      offset += n;
    }
    return result;
  }
  return {
    async receive() {
      const length = new DataView((await read(4)).buffer).getUint32(0);
      return event.parse(JSON.parse(decoder.decode(await read(length))));
    },
    async send(request: Request) {
      const data = encoder.encode(JSON.stringify(request));
      if (data.length > 65536) throw new Error("Oversized terminal request");
      const frame = new Uint8Array(data.length + 4);
      new DataView(frame.buffer).setUint32(0, data.length);
      frame.set(data, 4);
      await secure.write(frame);
    },
  };
}
