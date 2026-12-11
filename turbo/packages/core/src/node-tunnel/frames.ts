/**
 * Node tunnel frame codec (docs/node-tunnel-protocol.md). Pinned by
 * fixtures/node-tunnel/frames.json, which the Rust node loads as well.
 */

export const FRAME_HEADER_BYTES = 9;
export const MAX_FRAME_PAYLOAD_BYTES = 64 * 1024;
export const STREAM_WINDOW_BYTES = 4 * 1024 * 1024;
export const CONNECTION_WINDOW_BYTES = 4 * 1024 * 1024;
export const WINDOW_UPDATE_THRESHOLD_BYTES = 256 * 1024;
export const MAX_STREAMS = 128;
export const PROTOCOL_VERSION = 1;

export const FRAME = {
  OPEN: 0x01,
  OPEN_OK: 0x02,
  DATA: 0x03,
  WINDOW: 0x04,
  END: 0x05,
  RST: 0x06,
  ACK: 0x07,
  RESUME: 0x08,
  GOAWAY: 0x09,
  CONTROL: 0x0a,
} as const;

export interface TunnelFrame {
  readonly type: number;
  readonly streamId: number;
  readonly seq: number;
  readonly payload: Uint8Array;
}

const encoder = new TextEncoder();
const decoder = new TextDecoder();

export function encodeFrame(
  type: number,
  streamId: number,
  payload: Uint8Array = new Uint8Array(0),
  seq = 0,
): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(FRAME_HEADER_BYTES + payload.byteLength);
  const view = new DataView(out.buffer);
  view.setUint8(0, type);
  view.setUint32(1, streamId);
  view.setUint32(5, seq >>> 0);
  out.set(payload, FRAME_HEADER_BYTES);
  return out;
}

/** Returns null for a frame the protocol rejects (short, unknown type, oversized). */
export function decodeFrame(
  data: ArrayBuffer | Uint8Array,
): TunnelFrame | null {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  if (bytes.byteLength < FRAME_HEADER_BYTES) return null;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const type = view.getUint8(0);
  if (type < FRAME.OPEN || type > FRAME.CONTROL) return null;
  const payload = bytes.subarray(FRAME_HEADER_BYTES);
  if (payload.byteLength > MAX_FRAME_PAYLOAD_BYTES) return null;
  return {
    type,
    streamId: view.getUint32(1),
    seq: view.getUint32(5),
    payload,
  };
}

export function setFrameSeq(frame: Uint8Array, seq: number): void {
  new DataView(frame.buffer, frame.byteOffset, frame.byteLength).setUint32(
    5,
    seq >>> 0,
  );
}

/** ACK and RESUME are link-level and never sequenced. */
export function isSequencedFrame(type: number): boolean {
  return type !== FRAME.ACK && type !== FRAME.RESUME;
}

export function encodeUint32(value: number): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(4);
  new DataView(out.buffer).setUint32(0, value >>> 0);
  return out;
}

export function decodeUint32(payload: Uint8Array): number | null {
  if (payload.byteLength < 4) return null;
  return new DataView(
    payload.buffer,
    payload.byteOffset,
    payload.byteLength,
  ).getUint32(0);
}

export function encodeJson(value: unknown): Uint8Array<ArrayBuffer> {
  // Node's TextEncoder types return ArrayBufferLike; copy into an ArrayBuffer.
  return new Uint8Array(encoder.encode(JSON.stringify(value)));
}

export function decodeJson(payload: Uint8Array): unknown {
  try {
    return JSON.parse(decoder.decode(payload));
  } catch {
    return null;
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

export interface StreamError {
  readonly code: string;
  readonly message: string;
}

export function decodeReset(payload: Uint8Array): StreamError {
  const parsed = decodeJson(payload);
  if (
    isRecord(parsed) &&
    typeof parsed.code === "string" &&
    typeof parsed.message === "string"
  ) {
    return { code: parsed.code, message: parsed.message };
  }
  return { code: "internal", message: "Stream reset by node" };
}

export function decodeGoaway(
  payload: Uint8Array,
): { lastStreamId: number; reason: string } | null {
  const parsed = decodeJson(payload);
  if (
    isRecord(parsed) &&
    typeof parsed.lastStreamId === "number" &&
    typeof parsed.reason === "string"
  ) {
    return { lastStreamId: parsed.lastStreamId, reason: parsed.reason };
  }
  return null;
}
