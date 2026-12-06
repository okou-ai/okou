// Binary multiplexing frames carried over an `okou pipe` relay WebSocket.
// Layout: [type u8][streamId u32 BE][payload]. The relay forwards frames
// verbatim; both peers own framing, stream state and flow control.

export const PIPE_PROTOCOL_VERSION = 1;
export const FRAME_HEADER_BYTES = 5;
export const MAX_FRAME_PAYLOAD_BYTES = 64 * 1024;
// Per-stream receive window. Large enough for a trans-Pacific round trip,
// small enough that the relay never buffers more than the open windows.
export const STREAM_WINDOW_BYTES = 4 * 1024 * 1024;
export const WINDOW_UPDATE_THRESHOLD_BYTES = 256 * 1024;
export const MAX_STREAMS = 16;
export const KEEPALIVE_INTERVAL_MS = 30_000;
// The host is woken through Desktop Shell after the client connects.
export const PIPE_PAIR_TIMEOUT_MS = 90_000;

export const FRAME = {
  OPEN: 0x01,
  OPEN_OK: 0x02,
  DATA: 0x03,
  WINDOW: 0x04,
  END: 0x05,
  RST: 0x06,
  PING: 0x07,
  STDERR: 0x08,
  EXIT: 0x09,
} as const;

export type FrameType = (typeof FRAME)[keyof typeof FRAME];

export interface Frame {
  readonly type: number;
  readonly streamId: number;
  readonly payload: Uint8Array;
}

export function encodeFrame(
  type: FrameType,
  streamId: number,
  payload: Uint8Array = new Uint8Array(0),
): Uint8Array {
  const frame = new Uint8Array(FRAME_HEADER_BYTES + payload.byteLength);
  const view = new DataView(frame.buffer);
  view.setUint8(0, type);
  view.setUint32(1, streamId >>> 0, false);
  frame.set(payload, FRAME_HEADER_BYTES);
  return frame;
}

export function decodeFrame(data: ArrayBuffer | Uint8Array): Frame | null {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  if (bytes.byteLength < FRAME_HEADER_BYTES) return null;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  return {
    type: view.getUint8(0),
    streamId: view.getUint32(1, false),
    payload: bytes.subarray(FRAME_HEADER_BYTES),
  };
}

export function encodeUint32(value: number): Uint8Array {
  const bytes = new Uint8Array(4);
  new DataView(bytes.buffer).setUint32(0, value >>> 0, false);
  return bytes;
}

export function decodeUint32(payload: Uint8Array): number | null {
  if (payload.byteLength < 4) return null;
  return new DataView(
    payload.buffer,
    payload.byteOffset,
    payload.byteLength,
  ).getUint32(0, false);
}

export type OpenRequest =
  | { readonly v: number; readonly service: "exec"; readonly argv: string[] }
  | { readonly v: number; readonly service: "tcp"; readonly port: number };

export function encodeOpenRequest(request: OpenRequest): Uint8Array {
  return new TextEncoder().encode(JSON.stringify(request));
}

function isStringArray(value: unknown): value is string[] {
  return (
    Array.isArray(value) &&
    value.every((item) => {
      return typeof item === "string";
    })
  );
}

export function decodeOpenRequest(payload: Uint8Array): OpenRequest | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(new TextDecoder().decode(payload));
  } catch {
    return null;
  }
  if (typeof parsed !== "object" || parsed === null) return null;
  const record = parsed as Record<string, unknown>;
  if (typeof record.v !== "number") return null;
  if (record.service === "exec" && isStringArray(record.argv)) {
    return { v: record.v, service: "exec", argv: record.argv };
  }
  if (
    record.service === "tcp" &&
    typeof record.port === "number" &&
    Number.isInteger(record.port) &&
    record.port >= 1 &&
    record.port <= 65_535
  ) {
    return { v: record.v, service: "tcp", port: record.port };
  }
  return null;
}

export function encodeReset(message: string): Uint8Array {
  return new TextEncoder().encode(message.slice(0, 512));
}

export function decodeReset(payload: Uint8Array): string {
  return new TextDecoder().decode(payload) || "Stream reset by peer";
}
