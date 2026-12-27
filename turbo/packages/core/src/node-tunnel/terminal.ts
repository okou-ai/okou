import { interactiveChannel } from "./browser";
import type { NodeTunnelStream } from "./session";
import { parseTerminalEvent } from "./terminal-event";

export type TerminalAction =
  | { type: "list" }
  | { type: "create"; cwd?: string }
  | { type: "attach" | "take" | "end"; id: string };
export type TerminalInput =
  | { type: "input"; id: string; data: string }
  | { type: "resize"; id: string; cols: number; rows: number };

export function terminalChannel(stream: NodeTunnelStream) {
  return framedChannel<
    TerminalAction | TerminalInput,
    ReturnType<typeof parseTerminalEvent>
  >(stream, parseTerminalEvent);
}

export function framedChannel<Request, Reply>(
  stream: NodeTunnelStream,
  parse: (value: unknown) => Reply,
) {
  const channel = interactiveChannel(stream);
  const encoder = new TextEncoder();
  const decoder = new TextDecoder();
  return {
    get received() {
      return channel.received;
    },
    async receive() {
      const length = new DataView((await channel.read(4)).buffer).getUint32(0);
      if (length > 65536) throw new Error("Oversized terminal frame");
      return parse(JSON.parse(decoder.decode(await channel.read(length))));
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
