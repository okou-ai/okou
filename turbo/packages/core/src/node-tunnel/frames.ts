import type { Stream } from "@libp2p/interface";
import { byteStream, UnexpectedEOFError, type ByteStream } from "@libp2p/utils";
import type { NodeTunnelStream } from "./session";

export const PROTOCOL_VERSION = 2;
const MAX_HEADER_BYTES = 64 * 1024;
const encoder = new TextEncoder();
const decoder = new TextDecoder();

export function decodeJson(payload: Uint8Array): unknown {
  try {
    return JSON.parse(decoder.decode(payload));
  } catch {
    return null;
  }
}

export class Channel {
  private readonly bytes: ByteStream<Stream>;
  private failure?: Error;

  constructor(readonly stream: Stream) {
    this.bytes = byteStream(stream);
    stream.addEventListener("close", (event) => {
      this.failure = event.error;
    });
  }

  onClose(callback: () => void) {
    this.stream.addEventListener("close", callback, { once: true });
  }

  abort(error: Error) {
    this.stream.abort(error);
  }

  async readControl(): Promise<Record<string, unknown> | null> {
    // Only EOF before the first byte of a new message is a clean FIN.
    let prefix;
    try {
      prefix = await this.bytes.read({ bytes: 1 });
    } catch (error) {
      if (error instanceof UnexpectedEOFError && !this.failure) return null;
      throw error;
    }
    prefix.append(await this.bytes.read({ bytes: 3 }));
    return this.readPayload(prefix.getUint32(0));
  }

  async readHeader(): Promise<Record<string, unknown>> {
    return this.readPayload((await this.bytes.read({ bytes: 4 })).getUint32(0));
  }

  private async readPayload(length: number): Promise<Record<string, unknown>> {
    if (!length || length > MAX_HEADER_BYTES)
      throw new Error("Invalid tunnel header length");
    const value = decodeJson(
      (await this.bytes.read({ bytes: length })).subarray(),
    );
    if (!value || typeof value !== "object" || Array.isArray(value))
      throw new Error("Invalid tunnel header");
    return value as Record<string, unknown>;
  }

  async sendHeader(value: unknown): Promise<void> {
    const payload = encoder.encode(JSON.stringify(value));
    if (payload.byteLength > MAX_HEADER_BYTES)
      throw new Error("Tunnel header too large");
    const header = new Uint8Array(4 + payload.byteLength);
    new DataView(header.buffer).setUint32(0, payload.byteLength);
    header.set(payload, 4);
    await this.bytes.write(header);
  }

  body(): NodeTunnelStream {
    const { stream, bytes } = this;
    const reset = (code: string, message: string) => {
      stream.abort(new Error(`${code}: ${message}`));
    };
    stream.addEventListener("message", () => {
      if (stream.readStatus === "readable") stream.pause();
    });
    return {
      reset,
      readable: new ReadableStream<Uint8Array>({
        pull: async (controller) => {
          if (stream.readStatus === "paused") stream.resume();
          const chunk = await bytes.read();
          if (this.failure) throw this.failure;
          if (chunk === null) controller.close();
          else controller.enqueue(chunk.subarray());
        },
        cancel: () => {
          reset("cancelled", "Reader cancelled");
        },
      }),
      writable: new WritableStream<Uint8Array>({
        async write(chunk) {
          for (let offset = 0; offset < chunk.byteLength; offset += 65536) {
            if (!stream.send(chunk.subarray(offset, offset + 65536)))
              await stream.onDrain();
          }
        },
        close: () => {
          return stream.close();
        },
        abort: () => {
          reset("cancelled", "Writer cancelled");
        },
      }),
    };
  }
}
