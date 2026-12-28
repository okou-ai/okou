/**
 * Minimal HTTP/1.1 client over one tunnel stream. Each `svc:*` stream
 * carries exactly one request and its response (docs/node-tunnel-protocol.md, L5).
 */
import { createParser, TYPE } from "llhttp-wasm";
import { Uint8ArrayList } from "uint8arraylist";
import {
  NodeTunnelError,
  type NodeActivityLabels,
  type NodeTunnelSession,
  type NodeTunnelStream,
} from "./session";

const encoder = new TextEncoder();
const endOfHead = encoder.encode("\r\n\r\n");
const MAX_HEAD_BYTES = 64 * 1024;
const NODE_HOST = "okou-node";

export interface NodeTunnelResponse {
  readonly status: number;
  readonly headers: ReadonlyMap<string, string>;
  readonly body: ReadableStream<Uint8Array>;
  json(): Promise<unknown>;
  text(): Promise<string>;
}

export interface NodeTunnelRequest {
  readonly method: "GET" | "PUT" | "POST";
  readonly path: string;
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
  const lines = [`${method} ${path} HTTP/1.1`, `Host: ${NODE_HOST}`];
  for (const [name, value] of headers) {
    lines.push(`${name}: ${headerValue(value)}`);
  }
  return encoder.encode(`${lines.join("\r\n")}\r\n\r\n`);
}

export function requestHeaders(
  labels: NodeActivityLabels,
  extra: Record<string, string> = {},
): Array<[string, string]> {
  const headers: Array<[string, string]> = [["Connection", "close"]];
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

type TunnelResponse =
  | { upgraded: true; rest: Uint8Array }
  | {
      upgraded: false;
      status: number;
      headers: Map<string, string>;
      body: ReadableStream<Uint8Array>;
    };

// The WASM binding exposes header fragments as separate fields. Give it one
// bounded head so a split UTF-8 value or field name stays intact. Bytes after
// a 101 already belong to the upgraded protocol.
async function readHead(reader: ReadableStreamDefaultReader<Uint8Array>) {
  const bytes = new Uint8ArrayList();
  while (bytes.byteLength <= MAX_HEAD_BYTES) {
    const next = await reader.read();
    if (next.done)
      throw new NodeTunnelError("protocol_error", "Missing HTTP response head");
    const offset = Math.max(0, bytes.byteLength - endOfHead.length + 1);
    bytes.append(next.value);
    const index = bytes.indexOf(endOfHead, offset);
    if (index < 0) continue;
    const end = index + endOfHead.length;
    if (end > MAX_HEAD_BYTES) break;
    return { head: bytes.subarray(0, end), rest: bytes.subarray(end) };
  }
  throw new NodeTunnelError("protocol_error", "HTTP response head too large");
}

export async function readResponse(
  reader: ReadableStreamDefaultReader<Uint8Array>,
): Promise<TunnelResponse> {
  const { head, rest } = await readHead(reader);
  if (TYPE.RESPONSE === undefined) {
    throw new NodeTunnelError("protocol_error", "Missing HTTP response parser");
  }
  const parser = createParser(TYPE.RESPONSE);
  const headers = new Map<string, string>();
  let status: number | undefined;
  let complete = false;
  let released = false;
  const release = () => {
    if (released) return;
    released = true;
    parser.destroy();
  };
  parser.onHeadersComplete = (message) => {
    const fields = message.rawHeaders;
    for (let i = 0; i < fields.length; i += 2) {
      const name = fields[i];
      const value = fields[i + 1];
      if (!name || value === undefined) return -1;
      headers.set(name.toLowerCase(), value);
    }
    status = message.statusCode;
    // llhttp's return value 2 stops parsing exactly at the upgrade.
    return status === 101 ? 2 : 0;
  };
  parser.onMessageComplete = () => {
    complete = true;
    return 0;
  };
  const result = parser.execute(head);
  if (status === 101 && parser.getErrorName(result) === "HPE_PAUSED_UPGRADE") {
    release();
    return { upgraded: true, rest };
  }
  if (result || !status) {
    release();
    throw new NodeTunnelError("protocol_error", "Malformed HTTP response");
  }

  let emitted = false;
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      // A reset can arrive while the consumer is backpressured and no pull
      // is pending. Release the WASM allocation even if it never reads again.
      reader.closed.catch((error: unknown) => {
        if (!released) {
          release();
          controller.error(error);
        }
      });
      parser.onBody = (bytes) => {
        if (bytes.length) {
          emitted = true;
          controller.enqueue(bytes);
        }
        return 0;
      };
      parser.onMessageBegin = () => {
        return 1;
      }; // One response per tunnel stream.
      if (rest.length && parser.execute(rest)) {
        release();
        controller.error(
          new NodeTunnelError("protocol_error", "Malformed response body"),
        );
      } else if (complete) {
        release();
        controller.close();
      }
    },
    async pull(controller) {
      try {
        // A chunk length, extension or CRLF can arrive alone. A pull must
        // supply data or reach EOF before yielding back to the consumer.
        emitted = false;
        while (!complete && !emitted) {
          const next = await reader.read();
          if (released) return;
          const code = next.done ? parser.finish() : parser.execute(next.value);
          if (code || (next.done && !complete)) {
            throw new NodeTunnelError(
              "protocol_error",
              next.done ? "Truncated response body" : "Malformed response body",
            );
          }
        }
        if (complete) {
          release();
          controller.close();
        }
      } catch (error) {
        release();
        throw error;
      }
    },
    cancel(reason) {
      release();
      return reader.cancel(reason);
    },
  });
  return { upgraded: false, status, headers, body };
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

function fileOption(params: URLSearchParams, name: string) {
  const values = params.getAll(name);
  if (values.length > 1) {
    throw new NodeTunnelError("bad_request", `Duplicate ${name} option`);
  }
  return values[0];
}

function fileConditionFeature(
  { method, headers }: NodeTunnelRequest,
  { pathname, searchParams }: URL,
) {
  const write = method === "PUT" && pathname === "/v1/fs/write";
  const read = method === "GET" && pathname === "/v1/fs/read";
  // Older peers ignore conditions they don't understand.
  const expected = fileOption(searchParams, "expectedVersion");
  const conditions = Object.entries(headers ?? {}).filter(([name]) => {
    return name.toLowerCase().startsWith("if-");
  });
  const condition = conditions[0];
  if (condition) {
    if (
      !write ||
      conditions.length !== 1 ||
      condition[0].toLowerCase() !== "if-none-match" ||
      condition[1].trim() !== "*" ||
      expected !== undefined ||
      searchParams.has("overwrite")
    ) {
      throw new NodeTunnelError("bad_request", "Unsupported file condition");
    }
    return "writeConditional";
  }
  if (expected !== undefined) {
    if (!expected || (!read && !write) || searchParams.has("overwrite")) {
      throw new NodeTunnelError("bad_request", "Invalid expectedVersion");
    }
    return "fileVersion";
  }
  return undefined;
}

function requiredFileFeature(request: NodeTunnelRequest) {
  // The node routes both origin-form and absolute-form targets by pathname.
  const url = new URL(request.path, `http://${NODE_HOST}`);
  const { pathname, searchParams } = url;
  if (request.method === "PUT" || request.method === "POST") {
    if (pathname === "/v1/fs/rename") {
      fileOption(searchParams, "source");
      fileOption(searchParams, "destination");
    } else {
      fileOption(searchParams, "path");
    }
  }
  const condition = fileConditionFeature(request, url);
  if (condition) return condition;
  function flag(name: string, defaultValue = false) {
    const value = fileOption(searchParams, name);
    if (value === undefined) return defaultValue;
    if (value !== "true" && value !== "false") {
      throw new NodeTunnelError("bad_request", `Invalid ${name} option`);
    }
    return value === "true";
  }
  switch (pathname) {
    case "/v1/fs/write":
      return request.method === "PUT" && !flag("overwrite", true)
        ? "writeNoOverwrite"
        : undefined;
    case "/v1/fs/mkdir":
      return flag("parents") ? "mkdirParents" : "mkdir";
    case "/v1/fs/remove":
      return flag("recursive") ? "removeRecursive" : "remove";
    case "/v1/fs/rename":
      return flag("overwrite") ? "renameOverwrite" : "rename";
    case "/v1/fs/transfer":
      return "transfer";
    case "/v1/fs/tree":
      return "tree";
    case "/v1/fs/stat":
      return "stat";
    case "/v1/fs/entries":
      return "entries";
    default:
      return undefined;
  }
}

/** Sends one HTTP request to a `svc:*` target and returns the response. */
export async function nodeTunnelFetch(
  session: NodeTunnelSession,
  target: "svc:meta" | "svc:fs" | "svc:resources",
  request: NodeTunnelRequest,
): Promise<NodeTunnelResponse> {
  const { method, path } = request;
  const extra: Record<string, string> = { ...request.headers };
  if (target === "svc:fs") {
    const feature = requiredFileFeature({ method, path, headers: extra });
    if (feature && !session.welcome.fsFeatures?.includes(feature)) {
      throw new NodeTunnelError(
        "unsupported",
        `Node does not support ${feature}`,
      );
    }
  }
  const stream: NodeTunnelStream = await session.openStream(target, {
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
    if (body instanceof Uint8Array) {
      extra["Content-Length"] = String(body.byteLength);
    } else if (body) {
      extra["Transfer-Encoding"] = "chunked";
    }
    await writer.write(
      encodeRequestHead(method, path, requestHeaders(request, extra)),
    );
    if (body instanceof Uint8Array) {
      if (body.byteLength > 0) await writer.write(body);
    } else if (body) {
      await writeBody(writer, body);
    }
    await writer.close();
    const reader = stream.readable.getReader();
    const response = await readResponse(reader);
    if (response.upgraded)
      throw new NodeTunnelError("protocol_error", "Unexpected HTTP upgrade");
    const content = new Response(response.body);
    return {
      status: response.status,
      headers: response.headers,
      body: response.body,
      json: () => {
        return content.json();
      },
      text: () => {
        return content.text();
      },
    };
  } catch (error) {
    stream.reset("cancelled", "Request failed");
    throw error;
  } finally {
    request.signal?.removeEventListener("abort", onAbort);
  }
}
