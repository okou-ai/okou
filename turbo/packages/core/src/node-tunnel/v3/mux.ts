import { decodeJson } from "../frames";
import type { NodeTunnelStream, StreamChannel } from "../session";

/** 9-byte binary mux header: `[type: u8][streamId: u32 BE][length: u32 BE]`. */
export const MUX_HEADER_LEN = 9;
export const MAX_MUX_PAYLOAD = 256 * 1024;
export const INITIAL_STREAM_WINDOW = 1024 * 1024;
export const WINDOW_REFILL_THRESHOLD = 256 * 1024;

export const MuxFrameType = {
  OPEN: 1,
  DATA: 2,
  FIN: 3,
  RESET: 4,
  WINDOW: 5,
  DGRAM: 6,
} as const;

export type MuxFrame =
  | { readonly type: typeof MuxFrameType.OPEN; readonly streamId: number }
  | {
      readonly type: typeof MuxFrameType.DATA;
      readonly streamId: number;
      readonly payload: Uint8Array;
    }
  | { readonly type: typeof MuxFrameType.FIN; readonly streamId: number }
  | {
      readonly type: typeof MuxFrameType.RESET;
      readonly streamId: number;
      readonly reason: string;
    }
  | {
      readonly type: typeof MuxFrameType.WINDOW;
      readonly streamId: number;
      readonly credit: number;
    }
  | {
      readonly type: typeof MuxFrameType.DGRAM;
      readonly payload: Uint8Array;
    };

const encoder = new TextEncoder();
const decoder = new TextDecoder();
const MAX_HEADER_BYTES = 64 * 1024;

export function encodeMuxFrame(frame: MuxFrame): Uint8Array<ArrayBuffer> {
  switch (frame.type) {
    case MuxFrameType.OPEN:
    case MuxFrameType.FIN: {
      const buffer = new ArrayBuffer(MUX_HEADER_LEN);
      const view = new DataView(buffer);
      view.setUint8(0, frame.type);
      view.setUint32(1, frame.streamId, false);
      view.setUint32(5, 0, false);
      return new Uint8Array(buffer);
    }
    case MuxFrameType.DATA: {
      if (frame.payload.byteLength > MAX_MUX_PAYLOAD) {
        throw new Error(`Mux DATA payload exceeds ${MAX_MUX_PAYLOAD} bytes`);
      }
      const buffer = new ArrayBuffer(MUX_HEADER_LEN + frame.payload.byteLength);
      const view = new DataView(buffer);
      view.setUint8(0, MuxFrameType.DATA);
      view.setUint32(1, frame.streamId, false);
      view.setUint32(5, frame.payload.byteLength, false);
      const out = new Uint8Array(buffer);
      out.set(frame.payload, MUX_HEADER_LEN);
      return out;
    }
    case MuxFrameType.RESET: {
      const reasonBytes = encoder.encode(frame.reason).subarray(0, 1024);
      const buffer = new ArrayBuffer(MUX_HEADER_LEN + reasonBytes.byteLength);
      const view = new DataView(buffer);
      view.setUint8(0, MuxFrameType.RESET);
      view.setUint32(1, frame.streamId, false);
      view.setUint32(5, reasonBytes.byteLength, false);
      const out = new Uint8Array(buffer);
      out.set(reasonBytes, MUX_HEADER_LEN);
      return out;
    }
    case MuxFrameType.WINDOW: {
      const buffer = new ArrayBuffer(MUX_HEADER_LEN + 4);
      const view = new DataView(buffer);
      view.setUint8(0, MuxFrameType.WINDOW);
      view.setUint32(1, frame.streamId, false);
      view.setUint32(5, 4, false);
      view.setUint32(MUX_HEADER_LEN, frame.credit >>> 0, false);
      return new Uint8Array(buffer);
    }
    case MuxFrameType.DGRAM: {
      if (frame.payload.byteLength > MAX_MUX_PAYLOAD) {
        throw new Error(`Mux DGRAM payload exceeds ${MAX_MUX_PAYLOAD} bytes`);
      }
      const buffer = new ArrayBuffer(MUX_HEADER_LEN + frame.payload.byteLength);
      const view = new DataView(buffer);
      view.setUint8(0, MuxFrameType.DGRAM);
      view.setUint32(1, 0, false);
      view.setUint32(5, frame.payload.byteLength, false);
      const out = new Uint8Array(buffer);
      out.set(frame.payload, MUX_HEADER_LEN);
      return out;
    }
  }
}

export function decodeMuxFrame(bytes: Uint8Array): MuxFrame {
  if (bytes.byteLength < MUX_HEADER_LEN) {
    throw new Error("Truncated mux frame header");
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const frameType = view.getUint8(0);
  const streamId = view.getUint32(1, false);
  const payloadLen = view.getUint32(5, false);
  if (payloadLen > MAX_MUX_PAYLOAD) {
    throw new Error(`Mux frame payload length ${payloadLen} exceeds limit`);
  }
  if (bytes.byteLength !== MUX_HEADER_LEN + payloadLen) {
    throw new Error("Mux frame length mismatch");
  }
  const payload = bytes.subarray(MUX_HEADER_LEN);
  switch (frameType) {
    case MuxFrameType.OPEN: {
      if (streamId === 0 || payloadLen !== 0) {
        throw new Error("Invalid OPEN mux frame");
      }
      return { type: MuxFrameType.OPEN, streamId };
    }
    case MuxFrameType.DATA: {
      if (streamId === 0) {
        throw new Error("Invalid DATA mux frame streamId");
      }
      return { type: MuxFrameType.DATA, streamId, payload };
    }
    case MuxFrameType.FIN: {
      if (streamId === 0 || payloadLen !== 0) {
        throw new Error("Invalid FIN mux frame");
      }
      return { type: MuxFrameType.FIN, streamId };
    }
    case MuxFrameType.RESET: {
      if (streamId === 0) {
        throw new Error("Invalid RESET mux frame streamId");
      }
      return {
        type: MuxFrameType.RESET,
        streamId,
        reason: decoder.decode(payload),
      };
    }
    case MuxFrameType.WINDOW: {
      if (streamId === 0 || payloadLen !== 4) {
        throw new Error("Invalid WINDOW mux frame");
      }
      const credit = new DataView(
        payload.buffer,
        payload.byteOffset,
        payload.byteLength,
      ).getUint32(0, false);
      return { type: MuxFrameType.WINDOW, streamId, credit };
    }
    case MuxFrameType.DGRAM: {
      if (streamId !== 0) {
        throw new Error("Invalid DGRAM mux frame streamId");
      }
      return { type: MuxFrameType.DGRAM, payload };
    }
    default: {
      throw new Error(`Unknown mux frame type ${frameType}`);
    }
  }
}

export interface ByteDuplexStream {
  readonly readable: ReadableStream<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
  abort(error: Error): void;
  onClose(callback: () => void): void;
}

/**
 * Wraps any Web `ReadableStream`/`WritableStream` byte duplex (e.g. a native
 * WebTransport bidirectional stream or a 9-byte muxed WebSocket stream) as a
 * tunnel `StreamChannel` with 4-byte length-prefixed JSON header framing.
 */
export class ByteStreamChannel implements StreamChannel {
  private readonly reader: ReadableStreamDefaultReader<Uint8Array>;
  private readonly writer: WritableStreamDefaultWriter<Uint8Array>;
  private buffered: Uint8Array = new Uint8Array(0);
  private eof = false;
  private bodyClaimed = false;

  constructor(private readonly duplex: ByteDuplexStream) {
    this.reader = duplex.readable.getReader();
    this.writer = duplex.writable.getWriter();
  }

  onClose(callback: () => void): void {
    this.duplex.onClose(callback);
  }

  abort(error: Error): void {
    this.duplex.abort(error);
  }

  private appendBuffer(chunk: Uint8Array): void {
    if (chunk.byteLength === 0) return;
    if (this.buffered.byteLength === 0) {
      this.buffered = chunk;
      return;
    }
    const merged = new Uint8Array(this.buffered.byteLength + chunk.byteLength);
    merged.set(this.buffered, 0);
    merged.set(chunk, this.buffered.byteLength);
    this.buffered = merged;
  }

  private async readExact(
    count: number,
    allowCleanEofAtStart: boolean,
  ): Promise<Uint8Array | null> {
    while (this.buffered.byteLength < count) {
      if (this.eof) {
        if (allowCleanEofAtStart && this.buffered.byteLength === 0) {
          return null;
        }
        throw new Error("Unexpected EOF while reading tunnel frame");
      }
      const next = await this.reader.read();
      if (next.done) {
        this.eof = true;
        if (allowCleanEofAtStart && this.buffered.byteLength === 0) {
          return null;
        }
        throw new Error("Unexpected EOF while reading tunnel frame");
      }
      this.appendBuffer(next.value);
    }
    const slice = this.buffered.subarray(0, count);
    this.buffered = this.buffered.subarray(count);
    return slice;
  }

  private async readPayload(length: number): Promise<Record<string, unknown>> {
    if (!length || length > MAX_HEADER_BYTES) {
      throw new Error("Invalid tunnel header length");
    }
    const raw = await this.readExact(length, false);
    if (!raw) {
      throw new Error("Unexpected EOF while reading tunnel header");
    }
    const parsed = decodeJson(raw);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw new Error("Invalid tunnel header");
    }
    return parsed as Record<string, unknown>;
  }

  async readControl(): Promise<Record<string, unknown> | null> {
    const prefix = await this.readExact(4, true);
    if (!prefix) {
      return null;
    }
    const length = new DataView(
      prefix.buffer,
      prefix.byteOffset,
      prefix.byteLength,
    ).getUint32(0, false);
    return this.readPayload(length);
  }

  async readHeader(): Promise<Record<string, unknown>> {
    const prefix = await this.readExact(4, false);
    if (!prefix) {
      throw new Error("Unexpected EOF reading tunnel header");
    }
    const length = new DataView(
      prefix.buffer,
      prefix.byteOffset,
      prefix.byteLength,
    ).getUint32(0, false);
    return this.readPayload(length);
  }

  async sendHeader(value: unknown): Promise<void> {
    const payload = encoder.encode(JSON.stringify(value));
    if (payload.byteLength > MAX_HEADER_BYTES) {
      throw new Error("Tunnel header too large");
    }
    const frame = new Uint8Array(4 + payload.byteLength);
    new DataView(frame.buffer).setUint32(0, payload.byteLength, false);
    frame.set(payload, 4);
    await this.writer.write(frame);
  }

  pipelinedWritable(): WritableStream<Uint8Array> {
    const { writer, duplex } = this;
    return new WritableStream<Uint8Array>({
      write: async (chunk) => {
        await writer.write(chunk);
      },
      close: async () => {
        await writer.close();
      },
      abort: () => {
        duplex.abort(new Error("cancelled: Writer cancelled"));
      },
    });
  }

  body(): NodeTunnelStream {
    if (this.bodyClaimed) {
      throw new Error("Stream body already claimed");
    }
    this.bodyClaimed = true;
    const { reader, writer, duplex } = this;
    let initial = this.buffered;
    this.buffered = new Uint8Array(0);
    const reset = (code: string, message: string) => {
      duplex.abort(new Error(`${code}: ${message}`));
    };
    const readable = new ReadableStream<Uint8Array>({
      pull: async (controller) => {
        if (initial.byteLength > 0) {
          const chunk = initial;
          initial = new Uint8Array(0);
          controller.enqueue(chunk);
          return;
        }
        if (this.eof) {
          controller.close();
          return;
        }
        const next = await reader.read();
        if (next.done) {
          this.eof = true;
          controller.close();
          return;
        }
        controller.enqueue(next.value);
      },
      cancel: () => {
        reset("cancelled", "Reader cancelled");
      },
    });
    const writable = new WritableStream<Uint8Array>({
      write: async (chunk) => {
        await writer.write(chunk);
      },
      close: async () => {
        await writer.close();
      },
      abort: () => {
        reset("cancelled", "Writer cancelled");
      },
    });
    return { readable, writable, reset };
  }
}
