// Binary multiplexing frames carried over an `okou pipe` relay WebSocket.
// Layout: [type u8][streamId u32 BE][seq u32 BE][payload]. The relay forwards
// frames verbatim; both peers own framing, stream state and flow control.
//
// Every frame except ACK and RESUME is sequenced: `seq` numbers the frames one
// side sends, and the sender keeps each frame until the peer acknowledges it.
// When a relay connection drops, both sides reconnect to the same pipe and
// RESUME from the last frame they received, so streams survive the drop.

export const PIPE_PROTOCOL_VERSION = 1;
export const FRAME_HEADER_BYTES = 9;
export const MAX_FRAME_PAYLOAD_BYTES = 64 * 1024;
// Per-stream receive window. Large enough for a trans-Pacific round trip.
export const STREAM_WINDOW_BYTES = 4 * 1024 * 1024;
export const WINDOW_UPDATE_THRESHOLD_BYTES = 256 * 1024;
// Unacknowledged bytes one side may have in flight across all streams. It
// bounds what the relay and the replay buffer hold (Workers WebSockets have
// no backpressure) and how long a new stream queues behind bulk transfers.
export const CONNECTION_WINDOW_BYTES = 4 * 1024 * 1024;
export const ACK_THRESHOLD_BYTES = 256 * 1024;
export const MAX_STREAMS = 128;
// Liveness probes to the relay, which answers `ping` with `pong`.
export const HEARTBEAT_INTERVAL_MS = 10_000;
// A relay connection that stays silent this long is considered dead.
export const RELAY_SILENCE_TIMEOUT_MS = 30_000;
// How long a side keeps trying to reconnect after its connection drops.
export const RECONNECT_TIMEOUT_MS = 60_000;
// Each side acknowledges on every heartbeat, so the peer is heard at least
// that often. Hearing nothing from it for this long means it is gone even if
// the relay has not noticed, for example when a proxy keeps its dead
// connection open. It must exceed the longest legitimate gap: the peer's
// silence detection (up to 40 s) plus its reconnect timeout (60 s).
export const PEER_SILENCE_TIMEOUT_MS = 120_000;
// The host is woken through Desktop Shell after the client connects.
export const PIPE_PAIR_TIMEOUT_MS = 90_000;

export const FRAME = {
  OPEN: 0x01,
  OPEN_OK: 0x02,
  DATA: 0x03,
  WINDOW: 0x04,
  END: 0x05,
  RST: 0x06,
  // Unsequenced: the number of sequenced frames received so far.
  ACK: 0x07,
  // Unsequenced: sent after every (re)pairing; asks the peer to replay its
  // unacknowledged frames starting at the given count.
  RESUME: 0x08,
} as const;

export type FrameType = (typeof FRAME)[keyof typeof FRAME];

export interface Frame {
  readonly type: number;
  readonly streamId: number;
  readonly seq: number;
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

/** Stamps the sender's sequence number into an encoded frame. */
export function setFrameSeq(frame: Uint8Array, seq: number): void {
  new DataView(frame.buffer, frame.byteOffset, frame.byteLength).setUint32(
    5,
    seq >>> 0,
    false,
  );
}

export function decodeFrame(data: ArrayBuffer | Uint8Array): Frame | null {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  if (bytes.byteLength < FRAME_HEADER_BYTES) return null;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  return {
    type: view.getUint8(0),
    streamId: view.getUint32(1, false),
    seq: view.getUint32(5, false),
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

/** Optional remote-service target multiplexed over an `okou pipe` stream. */
export type PipeServiceKind = "exec" | "rsync";

/** Opens a stream to a loopback TCP port or remote service on the host. */
export interface OpenRequest {
  readonly v: number;
  readonly port: number;
  readonly service?: PipeServiceKind;
  readonly args?: readonly string[];
  readonly reason?: string;
  readonly threadId?: string;
  readonly threadTitle?: string;
}

export function encodeOpenRequest(request: OpenRequest): Uint8Array {
  return new TextEncoder().encode(JSON.stringify(request));
}

const MAX_OPEN_ARGS = 64;
const MAX_OPEN_ARG_BYTES = 4096;
const MAX_OPEN_REASON_BYTES = 512;

function parseOptionalOpenArgs(
  raw: unknown,
): { readonly ok: true; readonly value?: string[] } | { readonly ok: false } {
  if (raw === undefined) return { ok: true };
  if (
    !Array.isArray(raw) ||
    raw.length > MAX_OPEN_ARGS ||
    !raw.every((item) => {
      return (
        typeof item === "string" &&
        Buffer.byteLength(item, "utf8") <= MAX_OPEN_ARG_BYTES
      );
    })
  ) {
    return { ok: false };
  }
  return { ok: true, value: raw };
}

function parseOptionalOpenReason(
  raw: unknown,
): { readonly ok: true; readonly value?: string } | { readonly ok: false } {
  if (raw === undefined) return { ok: true };
  if (
    typeof raw !== "string" ||
    Buffer.byteLength(raw, "utf8") > MAX_OPEN_REASON_BYTES
  ) {
    return { ok: false };
  }
  const trimmed = raw.trim();
  return { ok: true, value: trimmed.length > 0 ? trimmed : undefined };
}

function parseOpenMetadata(record: Record<string, unknown>):
  | {
      readonly ok: true;
      readonly value: Pick<OpenRequest, "reason" | "threadId" | "threadTitle">;
    }
  | { readonly ok: false } {
  const parsedReason = parseOptionalOpenReason(record.reason);
  const parsedThreadId = parseOptionalOpenReason(record.threadId);
  const parsedThreadTitle = parseOptionalOpenReason(record.threadTitle);
  if (!parsedReason.ok || !parsedThreadId.ok || !parsedThreadTitle.ok) {
    return { ok: false };
  }
  return {
    ok: true,
    value: {
      ...(parsedReason.value !== undefined
        ? { reason: parsedReason.value }
        : {}),
      ...(parsedThreadId.value !== undefined
        ? { threadId: parsedThreadId.value }
        : {}),
      ...(parsedThreadTitle.value !== undefined
        ? { threadTitle: parsedThreadTitle.value }
        : {}),
    },
  };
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
  if (
    typeof record.v !== "number" ||
    typeof record.port !== "number" ||
    !Number.isInteger(record.port) ||
    record.port < 1 ||
    record.port > 65_535
  ) {
    return null;
  }
  let service: PipeServiceKind | undefined;
  if (record.service !== undefined) {
    if (record.service !== "exec" && record.service !== "rsync") {
      return null;
    }
    service = record.service;
  }
  const parsedArgs = parseOptionalOpenArgs(record.args);
  if (!parsedArgs.ok) return null;
  const parsedMeta = parseOpenMetadata(record);
  if (!parsedMeta.ok) return null;
  return {
    v: record.v,
    port: record.port,
    ...(service !== undefined ? { service } : {}),
    ...(parsedArgs.value !== undefined ? { args: parsedArgs.value } : {}),
    ...parsedMeta.value,
  };
}

export function encodeReset(message: string): Uint8Array {
  return new TextEncoder().encode(message.slice(0, 512));
}

export function decodeReset(payload: Uint8Array): string {
  return new TextDecoder().decode(payload) || "Stream reset by peer";
}
