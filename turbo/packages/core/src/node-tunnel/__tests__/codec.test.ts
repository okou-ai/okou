import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  encodeExecMessage,
} from "../exec-codec";
import { MAX_FRAME_PAYLOAD_BYTES, decodeFrame, encodeFrame } from "../frames";

interface FrameCase {
  name: string;
  type: number;
  streamId: number;
  seq: number;
  payloadHex: string;
  bytesHex: string;
}

interface InvalidFrameCase {
  name: string;
  bytesHex: string;
  zeroPayloadBytes: number;
}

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

const frames = fixture<{
  maxFramePayload: number;
  frames: FrameCase[];
  invalidFrames: InvalidFrameCase[];
}>("frames.json");
const exec = fixture<{ messages: ExecCase[] }>("exec-messages.json");

describe("node tunnel frames (shared fixtures)", () => {
  it("uses the shared payload limit", () => {
    expect(MAX_FRAME_PAYLOAD_BYTES).toBe(frames.maxFramePayload);
  });

  it.each(frames.frames)("encodes and decodes $name", (frame) => {
    const encoded = encodeFrame(
      frame.type,
      frame.streamId,
      fromHex(frame.payloadHex),
      frame.seq,
    );
    expect(toHex(encoded)).toBe(frame.bytesHex);

    const decoded = decodeFrame(fromHex(frame.bytesHex));
    expect(decoded).not.toBeNull();
    expect(decoded?.type).toBe(frame.type);
    expect(decoded?.streamId).toBe(frame.streamId);
    expect(decoded?.seq).toBe(frame.seq);
    expect(toHex(decoded?.payload ?? new Uint8Array())).toBe(frame.payloadHex);
  });

  it.each(frames.invalidFrames)("rejects $name", (frame) => {
    const header = fromHex(frame.bytesHex);
    const bytes = new Uint8Array(header.byteLength + frame.zeroPayloadBytes);
    bytes.set(header, 0);
    expect(decodeFrame(bytes)).toBeNull();
  });
});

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

  it("rejects a message above the payload limit", () => {
    const header = new Uint8Array([EXEC_MESSAGE.STDOUT, 0, 1, 0, 1]);
    expect(() => {
      return new ExecMessageDecoder().push(header);
    }).toThrow("Exec message exceeds the payload limit");
  });
});
