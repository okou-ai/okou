import { decodeJson } from "../protocol";
import type { NodeTunnelStream, StreamChannel } from "../session";

const encoder = new TextEncoder();
const MAX_HEADER_BYTES = 64 * 1024;

export interface ByteDuplexStream {
  readonly readable: ReadableStream<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
  abort(error: Error): void;
  onClose(callback: () => void): void;
}

/**
 * Wraps any Web `ReadableStream`/`WritableStream` byte duplex (e.g. an
 * `iroh-wasm` QUIC bidirectional stream) as a tunnel `StreamChannel` with
 * 4-byte length-prefixed JSON header framing.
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
