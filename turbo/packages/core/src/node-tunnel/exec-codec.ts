/**
 * `svc:exec` message framing after `101 Switching Protocols`:
 * type (u8) | length (u32 BE) | payload. Pinned by
 * fixtures/node-tunnel/exec-messages.json.
 */

import { Uint8ArrayList } from "uint8arraylist";

export const EXEC_MESSAGE = {
  STDIN: 0x01,
  STDIN_EOF: 0x02,
  SIGNAL: 0x03,
  STDOUT: 0x11,
  STDERR: 0x12,
  EXIT: 0x13,
  ERROR: 0x14,
  STARTED: 0x15,
  TRUNCATED: 0x16,
} as const;

export const EXEC_HEADER_BYTES = 5;
export const MAX_EXEC_PAYLOAD_BYTES = 64 * 1024;

export interface ExecMessage {
  readonly type: number;
  readonly payload: Uint8Array;
}

export function encodeExecMessage(
  type: number,
  payload: Uint8Array = new Uint8Array(0),
): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(EXEC_HEADER_BYTES + payload.byteLength);
  const view = new DataView(out.buffer);
  view.setUint8(0, type);
  view.setUint32(1, payload.byteLength);
  out.set(payload, EXEC_HEADER_BYTES);
  return out;
}

/** Incremental decoder for a byte stream of exec messages. */
export class ExecMessageDecoder {
  private readonly buffer = new Uint8ArrayList();

  /** Appends bytes and returns every complete message; throws on oversize. */
  push(chunk: Uint8Array): ExecMessage[] {
    if (chunk.byteLength) this.buffer.append(chunk);
    const messages: ExecMessage[] = [];
    while (this.buffer.byteLength >= EXEC_HEADER_BYTES) {
      const length = this.buffer.getUint32(1);
      if (length > MAX_EXEC_PAYLOAD_BYTES) {
        throw new Error("Exec message exceeds the payload limit");
      }
      const end = EXEC_HEADER_BYTES + length;
      if (this.buffer.byteLength < end) break;
      messages.push({
        type: this.buffer.get(0),
        payload: this.buffer.slice(EXEC_HEADER_BYTES, end),
      });
      this.buffer.consume(end);
    }
    return messages;
  }

  get pendingBytes(): number {
    return this.buffer.byteLength;
  }
}
