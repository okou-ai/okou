import { reader, type Reader } from "it-reader";
import { isUint8ArrayList } from "uint8arraylist";
import { decodeJson } from "../protocol";
import type { NodeTunnelStream, StreamChannel } from "../session";

const encoder = new TextEncoder();
const MAX_HEADER_BYTES = 64 * 1024;

export interface ByteDuplexStream {
  readonly readAhead?: StreamChannel["readAhead"];
  readonly readable: ReadableStream<Uint8Array> | AsyncIterable<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
  abort(error: Error): void;
  onClose(callback: () => void): void;
}

async function* chunks(stream: ReadableStream<Uint8Array>) {
  const input = stream.getReader();
  try {
    for (;;) {
      const next = await input.read();
      if (next.done) return;
      if (next.value.length) yield next.value;
    }
  } finally {
    input.releaseLock();
  }
}

export function underReadBytes(error: unknown): number | undefined {
  if (
    error instanceof Error &&
    "code" in error &&
    error.code === "ERR_UNDER_READ" &&
    "buffer" in error &&
    isUint8ArrayList(error.buffer)
  ) {
    return error.buffer.byteLength;
  }
  return undefined;
}

/**
 * Wraps any Web `ReadableStream`/`WritableStream` byte duplex (e.g. an
 * `iroh-wasm` QUIC bidirectional stream) as a tunnel `StreamChannel` with
 * 4-byte length-prefixed JSON header framing.
 */
export class ByteStreamChannel implements StreamChannel {
  private readonly reader: Reader;
  private readonly writer: WritableStreamDefaultWriter<Uint8Array>;
  private bodyClaimed = false;

  constructor(private readonly duplex: ByteDuplexStream) {
    this.reader = reader(
      "getReader" in duplex.readable
        ? chunks(duplex.readable)
        : duplex.readable,
    );
    this.writer = duplex.writable.getWriter();
  }

  get readAhead() {
    return this.duplex.readAhead;
  }

  onClose(callback: () => void): void {
    this.duplex.onClose(callback);
  }

  abort(error: Error): void {
    this.duplex.abort(error);
  }

  private async readPayload(length: number): Promise<Record<string, unknown>> {
    if (!length || length > MAX_HEADER_BYTES) {
      throw new Error("Invalid tunnel header length");
    }
    const raw = await this.reader.next(length);
    if (raw.done) {
      throw new Error("Unexpected EOF while reading tunnel header");
    }
    const parsed = decodeJson(raw.value.subarray());
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw new Error("Invalid tunnel header");
    }
    return parsed as Record<string, unknown>;
  }

  async readControl(): Promise<Record<string, unknown> | null> {
    const prefix = await this.reader.next(4).catch((error: unknown) => {
      // EOF between control records is a clean FIN. A partial prefix is not.
      if (underReadBytes(error) === 0) return null;
      throw error;
    });
    if (!prefix || prefix.done) return null;
    return this.readPayload(prefix.value.getUint32(0));
  }

  async readHeader(): Promise<Record<string, unknown>> {
    const value = await this.readControl();
    if (!value) throw new Error("Unexpected EOF reading tunnel header");
    return value;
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

  body(opened?: Promise<void>): NodeTunnelStream {
    if (this.bodyClaimed) {
      throw new Error("Stream body already claimed");
    }
    this.bodyClaimed = true;
    const { reader, writer, duplex } = this;
    const reset = (code: string, message: string) => {
      duplex.abort(new Error(`${code}: ${message}`));
    };
    // Reads share the header reader. Writes can flow immediately, but a
    // rejected Open must surface the peer's policy error even after a reset.
    const readable = new ReadableStream<Uint8Array>(
      {
        async start() {
          try {
            await opened;
          } catch (error) {
            reset("refused", "Open failed");
            throw error;
          }
        },
        pull: async (controller) => {
          const next = await reader.next();
          if (next.done) controller.close();
          else controller.enqueue(next.value.subarray());
        },
        cancel: () => {
          reset("cancelled", "Reader cancelled");
        },
      },
      { highWaterMark: 16 },
    );
    async function write(operation: Promise<void>) {
      try {
        await operation;
      } catch (error) {
        await opened;
        throw error;
      }
    }
    const writable = new WritableStream<Uint8Array>({
      write(chunk) {
        return write(writer.write(chunk));
      },
      close() {
        return write(writer.close());
      },
      abort() {
        reset("cancelled", "Writer cancelled");
      },
    });
    return { readable, writable, reset };
  }
}
