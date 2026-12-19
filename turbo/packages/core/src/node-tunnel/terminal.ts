import {
  int,
  gte,
  lte,
  optional,
  object,
  record,
  literal,
  boolean,
  array,
  regex,
  string,
  discriminatedUnion,
} from "zod/mini";
import { secureDesktopStream } from "./browser";
import type { NodeTunnelStream } from "./session";

// The wire format accepts RFC 9562 UUIDs including Nil and Max. Keep the
// pattern static because this schema also ships in the embedded iOS client.
const terminalId = string().check(
  regex(
    /^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$/u,
  ),
);
const size = {
  cols: int().check(gte(2), lte(400)),
  rows: int().check(gte(2), lte(160)),
};
const event = discriminatedUnion("type", [
  object({
    type: literal("list"),
    ids: array(terminalId),
    titles: optional(record(terminalId, string())),
  }),
  object({ type: literal("snapshot"), id: terminalId, ...size }),
  object({ type: literal("size"), ...size }),
  object({ type: literal("output"), data: string() }),
  object({ type: literal("control"), control: boolean() }),
  object({ type: literal("ended"), id: terminalId }),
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
  return {
    async receive() {
      const length = new DataView((await secure.read(4)).buffer).getUint32(0);
      if (length > 65536) throw new Error("Oversized terminal frame");
      return event.parse(JSON.parse(decoder.decode(await secure.read(length))));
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
