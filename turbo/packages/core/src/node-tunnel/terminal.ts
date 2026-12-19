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
import { interactiveChannel, type InteractiveAccess } from "./browser";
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
  access: InteractiveAccess,
) {
  const channel = await interactiveChannel(stream, access, "okou-terminal-v1");
  const encoder = new TextEncoder();
  const decoder = new TextDecoder();
  return {
    async receive() {
      const length = new DataView((await channel.read(4)).buffer).getUint32(0);
      if (length > 65536) throw new Error("Oversized terminal frame");
      return event.parse(
        JSON.parse(decoder.decode(await channel.read(length))),
      );
    },
    async send(request: Request) {
      const data = encoder.encode(JSON.stringify(request));
      if (data.length > 65536) throw new Error("Oversized terminal request");
      const frame = new Uint8Array(data.length + 4);
      new DataView(frame.buffer).setUint32(0, data.length);
      frame.set(data, 4);
      await channel.write(frame);
    },
  };
}
