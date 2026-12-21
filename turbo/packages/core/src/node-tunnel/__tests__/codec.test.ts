import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  encodeExecMessage,
  MAX_EXEC_PAYLOAD_BYTES,
} from "../exec-codec";
interface ExecCase {
  name: string;
  type: number;
  payloadHex: string;
  bytesHex: string;
}

function fixture<T>(name: string): T {
  return JSON.parse(
    readFileSync(
      new URL(
        `../../../../../../fixtures/node-tunnel/${name}`,
        import.meta.url,
      ),
      "utf8",
    ),
  ) as T;
}

const fromHex = (hex: string) => {
  return new Uint8Array(Buffer.from(hex, "hex"));
};
const toHex = (bytes: Uint8Array) => {
  return Buffer.from(bytes).toString("hex");
};

const exec = fixture<{ messages: ExecCase[] }>("exec-messages.json");

describe("svc:exec messages (shared fixtures)", () => {
  it.each(exec.messages)("encodes $name", (message) => {
    expect(
      toHex(encodeExecMessage(message.type, fromHex(message.payloadHex))),
    ).toBe(message.bytesHex);
  });

  it("decodes every fixture from one byte stream split at every byte", () => {
    const stream = fromHex(
      exec.messages
        .map((m) => {
          return m.bytesHex;
        })
        .join(""),
    );
    const decoder = new ExecMessageDecoder();
    const decoded = [];
    for (const byte of stream) {
      decoded.push(...decoder.push(new Uint8Array([byte])));
    }
    expect(
      decoded.map((m) => {
        return [m.type, toHex(m.payload)];
      }),
    ).toStrictEqual(
      exec.messages.map((m) => {
        return [m.type, m.payloadHex];
      }),
    );
    expect(decoder.pendingBytes).toBe(0);
  });

  it("delivers a fragmented maximum frame and the next frame together", () => {
    const payload = new Uint8Array(MAX_EXEC_PAYLOAD_BYTES).fill(42);
    const frame = encodeExecMessage(EXEC_MESSAGE.STDOUT, payload);
    const decoder = new ExecMessageDecoder();
    for (let offset = 0; offset < payload.length; offset += 1024) {
      expect(decoder.push(frame.subarray(offset, offset + 1024))).toStrictEqual(
        [],
      );
    }
    const tail = frame.subarray(payload.length);
    const eof = encodeExecMessage(EXEC_MESSAGE.STDIN_EOF);
    expect(decoder.push(new Uint8Array([...tail, ...eof]))).toStrictEqual([
      { type: EXEC_MESSAGE.STDOUT, payload },
      { type: EXEC_MESSAGE.STDIN_EOF, payload: new Uint8Array(0) },
    ]);
    expect(decoder.pendingBytes).toBe(0);
  });

  it("rejects a message above the payload limit", () => {
    const header = new Uint8Array([EXEC_MESSAGE.STDOUT, 0, 1, 0, 1]);
    expect(() => {
      return new ExecMessageDecoder().push(header);
    }).toThrow("Exec message exceeds the payload limit");
  });
});
