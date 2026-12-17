/**
 * Minimal HTTP/1.1 client over one tunnel stream. Each `svc:*` stream
 * carries exactly one request and its response (docs/node-tunnel-protocol.md, L5).
 */
import {
  NodeTunnelError,
  type NodeActivityLabels,
  type NodeTunnelSession,
  type NodeTunnelStream,
} from "./session";

const encoder = new TextEncoder();
const decoder = new TextDecoder();
const MAX_HEAD_BYTES = 64 * 1024;

export interface NodeTunnelResponse {
  readonly status: number;
  readonly headers: ReadonlyMap<string, string>;
  readonly body: ReadableStream<Uint8Array>;
  json(): Promise<unknown>;
  text(): Promise<string>;
}

export interface NodeTunnelRequest {
  readonly method: "GET" | "PUT";
  readonly path: string;
  readonly ticket: string;
  readonly headers?: Record<string, string>;
  readonly body?: Uint8Array | ReadableStream<Uint8Array>;
  readonly reason?: string;
  readonly threadId?: string;
  readonly threadTitle?: string;
  readonly signal?: AbortSignal;
}

function headerValue(value: string): string {
  return value.replace(/[\r\n]+/g, " ");
}

/** Serializes a request head; values are stripped of CR/LF. */
export function encodeRequestHead(
  method: string,
  path: string,
  headers: ReadonlyArray<readonly [string, string]>,
): Uint8Array {
  const lines = [`${method} ${path} HTTP/1.1`, "Host: okou-node"];
  for (const [name, value] of headers) {
    lines.push(`${name}: ${headerValue(value)}`);
  }
  return encoder.encode(`${lines.join("\r\n")}\r\n\r\n`);
}

export function requestHeaders(
  ticket: string,
  labels: NodeActivityLabels,
  extra: Record<string, string> = {},
): Array<[string, string]> {
  const headers: Array<[string, string]> = [
    ["Authorization", `Bearer ${ticket}`],
    ["Connection", "close"],
  ];
  if (labels.reason) headers.push(["X-Okou-Reason", labels.reason]);
  if (labels.threadId) headers.push(["X-Okou-Thread-Id", labels.threadId]);
  if (labels.threadTitle) {
    headers.push(["X-Okou-Thread-Title", labels.threadTitle]);
  }
  for (const [name, value] of Object.entries(extra)) {
    headers.push([name, value]);
  }
  return headers;
}

export interface ResponseHead {
  readonly status: number;
  readonly headers: Map<string, string>;
  /** Bytes read past the head; they belong to the body. */
  readonly rest: Uint8Array<ArrayBuffer>;
}

function concat(a: Uint8Array, b: Uint8Array): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(a.byteLength + b.byteLength);
  out.set(a, 0);
  out.set(b, a.byteLength);
  return out;
}

function findHeadEnd(bytes: Uint8Array): number {
  for (let i = 0; i + 3 < bytes.byteLength; i += 1) {
    if (
      bytes[i] === 13 &&
      bytes[i + 1] === 10 &&
      bytes[i + 2] === 13 &&
      bytes[i + 3] === 10
    ) {
      return i;
    }
  }
  return -1;
}

/** Reads and parses the response head from a stream reader. */
export async function readResponseHead(
  reader: ReadableStreamDefaultReader<Uint8Array>,
): Promise<ResponseHead> {
  let buffer: Uint8Array<ArrayBuffer> = new Uint8Array(0);
  for (;;) {
    const end = findHeadEnd(buffer);
    if (end !== -1) {
      const lines = decoder.decode(buffer.subarray(0, end)).split("\r\n");
      const statusMatch = /^HTTP\/1\.[01] (\d{3})/.exec(lines[0] ?? "");
      if (!statusMatch?.[1]) {
        throw new NodeTunnelError("protocol_error", "Malformed HTTP response");
      }
      const headers = new Map<string, string>();
      for (const line of lines.slice(1)) {
        const colon = line.indexOf(":");
        if (colon <= 0) continue;
        headers.set(
          line.slice(0, colon).trim().toLowerCase(),
          line.slice(colon + 1).trim(),
        );
      }
      return {
        status: Number(statusMatch[1]),
        headers,
        rest: buffer.slice(end + 4),
      };
    }
    if (buffer.byteLength > MAX_HEAD_BYTES) {
      throw new NodeTunnelError(
        "protocol_error",
        "HTTP response head too large",
      );
    }
    const { value, done } = await reader.read();
    if (done) {
      throw new NodeTunnelError(
        "protocol_error",
        "Node closed the stream before responding",
      );
    }
    buffer = concat(buffer, value);
  }
}

/** Body stream framed by Content-Length, chunked encoding, or end of stream. */
function bodyStream(
  head: ResponseHead,
  reader: ReadableStreamDefaultReader<Uint8Array>,
): ReadableStream<Uint8Array> {
  const lengthHeader = head.headers.get("content-length");
  const chunked =
    head.headers.get("transfer-encoding")?.toLowerCase().includes("chunked") ??
    false;
  let pending: Uint8Array<ArrayBuffer> = head.rest;
  let remaining = lengthHeader === undefined ? null : Number(lengthHeader);

  async function more(): Promise<boolean> {
    const { value, done } = await reader.read();
    if (done) return false;
    pending = concat(pending, value);
    return true;
  }

  if (chunked) {
    let chunkLeft = 0;
    let finished = false;
    return new ReadableStream<Uint8Array>({
      pull: async (controller) => {
        for (;;) {
          if (finished) {
            controller.close();
            return;
          }
          if (chunkLeft > 0) {
            if (pending.byteLength === 0 && !(await more())) {
              controller.error(
                new NodeTunnelError("protocol_error", "Truncated chunked body"),
              );
              return;
            }
            const take = Math.min(chunkLeft, pending.byteLength);
            controller.enqueue(pending.slice(0, take));
            pending = pending.slice(take);
            chunkLeft -= take;
            if (chunkLeft === 0) {
              while (pending.byteLength < 2) {
                if (!(await more())) break;
              }
              pending = pending.slice(2);
            }
            return;
          }
          let lineEnd = -1;
          for (;;) {
            lineEnd = pending.findIndex((byte, index) => {
              return byte === 13 && pending[index + 1] === 10;
            });
            if (lineEnd !== -1) break;
            if (!(await more())) {
              controller.error(
                new NodeTunnelError("protocol_error", "Truncated chunked body"),
              );
              return;
            }
          }
          const size = Number.parseInt(
            decoder.decode(pending.subarray(0, lineEnd)).split(";")[0] ?? "",
            16,
          );
          pending = pending.slice(lineEnd + 2);
          if (!Number.isFinite(size)) {
            controller.error(
              new NodeTunnelError("protocol_error", "Malformed chunk size"),
            );
            return;
          }
          if (size === 0) {
            finished = true;
            continue;
          }
          chunkLeft = size;
        }
      },
      cancel: async (reason) => {
        await reader.cancel(reason);
      },
    });
  }

  return new ReadableStream<Uint8Array>({
    pull: async (controller) => {
      if (remaining === 0) {
        controller.close();
        return;
      }
      if (pending.byteLength === 0 && !(await more())) {
        if (remaining === null) {
          controller.close();
        } else {
          controller.error(
            new NodeTunnelError("protocol_error", "Truncated response body"),
          );
        }
        return;
      }
      const take =
        remaining === null
          ? pending.byteLength
          : Math.min(remaining, pending.byteLength);
      controller.enqueue(pending.slice(0, take));
      pending = pending.slice(take);
      if (remaining !== null) remaining -= take;
    },
    cancel: async (reason) => {
      await reader.cancel(reason);
    },
  });
}

async function readAll(body: ReadableStream<Uint8Array>): Promise<Uint8Array> {
  const reader = body.getReader();
  let out: Uint8Array<ArrayBuffer> = new Uint8Array(0);
  for (;;) {
    const { value, done } = await reader.read();
    if (done) return out;
    out = concat(out, value);
  }
}

async function writeBody(
  writer: WritableStreamDefaultWriter<Uint8Array>,
  body: ReadableStream<Uint8Array>,
): Promise<void> {
  const reader = body.getReader();
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    if (value.byteLength === 0) continue;
    await writer.write(encoder.encode(`${value.byteLength.toString(16)}\r\n`));
    await writer.write(value);
    await writer.write(encoder.encode("\r\n"));
  }
  await writer.write(encoder.encode("0\r\n\r\n"));
}

/** Sends one HTTP request to a `svc:*` target and returns the response. */
export async function nodeTunnelFetch(
  session: NodeTunnelSession,
  target: "svc:meta" | "svc:fs" | "svc:resources",
  request: NodeTunnelRequest,
): Promise<NodeTunnelResponse> {
  const stream: NodeTunnelStream = await session.openStream(target, {
    reason: request.reason,
    signal: request.signal,
    pipelined: true,
  });
  const onAbort = () => {
    stream.reset("cancelled", "Request aborted");
  };
  request.signal?.addEventListener("abort", onAbort, { once: true });
  try {
    const writer = stream.writable.getWriter();
    const body = request.body;
    const extra: Record<string, string> = { ...request.headers };
    if (body instanceof Uint8Array) {
      extra["Content-Length"] = String(body.byteLength);
    } else if (body) {
      extra["Transfer-Encoding"] = "chunked";
    }
    await writer.write(
      encodeRequestHead(
        request.method,
        request.path,
        requestHeaders(request.ticket, request, extra),
      ),
    );
    if (body instanceof Uint8Array) {
      if (body.byteLength > 0) await writer.write(body);
    } else if (body) {
      await writeBody(writer, body);
    }
    await writer.close();
    const reader = stream.readable.getReader();
    const head = await readResponseHead(reader);
    const responseBody = bodyStream(head, reader);
    return {
      status: head.status,
      headers: head.headers,
      body: responseBody,
      json: async () => {
        return JSON.parse(decoder.decode(await readAll(responseBody)));
      },
      text: async () => {
        return decoder.decode(await readAll(responseBody));
      },
    };
  } catch (error) {
    stream.reset("cancelled", "Request failed");
    throw error;
  } finally {
    request.signal?.removeEventListener("abort", onAbort);
  }
}
