import { interactiveChannel, type InteractiveAccess } from "./browser";
import type { NodeTunnelStream } from "./session";
import { parseTerminalEvent } from "./terminal-event";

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
      return parseTerminalEvent(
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
