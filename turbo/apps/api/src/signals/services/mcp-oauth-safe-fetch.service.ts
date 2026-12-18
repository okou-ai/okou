import { Buffer } from "node:buffer";
import { resolve4, resolve6 } from "node:dns/promises";
import type { IncomingMessage } from "node:http";
import { request as httpsRequest } from "node:https";
import type { Readable } from "node:stream";
import {
  brotliDecompress,
  createBrotliDecompress,
  createGunzip,
  createInflate,
  gunzip,
  inflate,
} from "node:zlib";

import type { FetchLike } from "@modelcontextprotocol/client";
import { validateBaseUrlHostPolicy } from "@okouai/connectors/firewall-types";

import { createDeferredPromise, settle } from "../utils";

const MCP_OAUTH_MAX_HEADER_BYTES = 16 * 1024;
const MCP_OAUTH_MAX_RESPONSE_BYTES = 64 * 1024;
const MCP_OAUTH_MAX_REDIRECTS = 3;

const MISSING_DNS_RECORD_CODES: readonly string[] = Object.freeze([
  "ENODATA",
  "ENOTFOUND",
]);
const TRANSIENT_DNS_ERROR_CODES: readonly string[] = Object.freeze([
  "EAI_AGAIN",
  "ECONNREFUSED",
  "EFORMERR",
  "ENOTIMP",
  "EREFUSED",
  "ESERVFAIL",
  "ETIMEDOUT",
  "ETIMEOUT",
]);

const ALLOWED_METHODS = Object.freeze(["GET", "HEAD", "POST"]);
const REDIRECT_STATUSES = Object.freeze([301, 302, 303, 307, 308]);
const FORBIDDEN_REQUEST_HEADERS = Object.freeze([
  "connection",
  "cookie",
  "host",
  "keep-alive",
  "proxy-authenticate",
  "proxy-authorization",
  "set-cookie",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
]);
const REDIRECT_SENSITIVE_HEADERS = [
  "authorization",
  "cookie",
  "proxy-authorization",
] as const;

interface SerializedRequest {
  readonly method: "GET" | "HEAD" | "POST";
  readonly headers: Headers;
  readonly body: Buffer | undefined;
}

type RequestOutcome =
  | { readonly ok: true; readonly response: Response }
  | { readonly ok: false; readonly error: unknown };

export class McpOAuthUnsafeUrlError extends Error {
  constructor() {
    super("MCP OAuth URL is not allowed");
    this.name = "McpOAuthUnsafeUrlError";
  }
}

export class McpOAuthUnattributedResponseError extends Error {
  constructor(readonly response: Response) {
    super(
      "The Access-protected request failed; its source is unknown. Check network access and application authentication, then retry explicitly",
    );
    this.name = "McpOAuthUnattributedResponseError";
  }
}

function allowedUrl(input: string | URL): URL {
  const url = new URL(input);
  if (url.protocol !== "https:" || url.username || url.password || url.hash) {
    throw new McpOAuthUnsafeUrlError();
  }
  return url;
}

export function validateMcpOAuthUrl(input: string | URL): string {
  return allowedUrl(input).href;
}

function requestMethod(
  method: string | undefined,
): SerializedRequest["method"] {
  const normalized = (method ?? "GET").toUpperCase();
  if (
    !ALLOWED_METHODS.some((allowedMethod) => {
      return allowedMethod === normalized;
    })
  ) {
    throw new Error(`MCP OAuth request method is not allowed: ${normalized}`);
  }
  if (normalized === "GET" || normalized === "HEAD") {
    return normalized;
  }
  return "POST";
}

function validateRequestHeaders(headers: Headers): void {
  for (const name of FORBIDDEN_REQUEST_HEADERS) {
    if (headers.has(name)) {
      throw new Error(`MCP OAuth request header is not allowed: ${name}`);
    }
  }
}

function serializeRequestBody(
  body: RequestInit["body"],
  headers: Headers,
): Buffer | undefined {
  if (body === undefined || body === null) {
    headers.delete("content-length");
    return undefined;
  }

  let serialized: Buffer;
  if (typeof body === "string") {
    serialized = Buffer.from(body);
  } else if (body instanceof URLSearchParams) {
    if (!headers.has("content-type")) {
      headers.set(
        "content-type",
        "application/x-www-form-urlencoded;charset=UTF-8",
      );
    }
    serialized = Buffer.from(body.toString());
  } else if (body instanceof ArrayBuffer) {
    serialized = Buffer.from(body);
  } else if (ArrayBuffer.isView(body)) {
    serialized = Buffer.from(body.buffer, body.byteOffset, body.byteLength);
  } else {
    throw new Error("MCP OAuth request body type is not supported");
  }

  headers.set("content-length", String(serialized.byteLength));
  return serialized;
}

function serializedRequest(init: RequestInit | undefined): SerializedRequest {
  const method = requestMethod(init?.method);
  const headers = new Headers(init?.headers);
  validateRequestHeaders(headers);
  if (!headers.has("accept-encoding")) {
    headers.set("accept-encoding", "identity");
  }
  const body = serializeRequestBody(init?.body, headers);
  if ((method === "GET" || method === "HEAD") && body) {
    throw new Error(`MCP OAuth ${method} requests cannot have a body`);
  }
  return { method, headers, body };
}

function responseHeaders(
  rawHeaders: Readonly<Record<string, string | string[] | undefined>>,
): Headers {
  const headers = new Headers();
  for (const [name, value] of Object.entries(rawHeaders)) {
    if (Array.isArray(value)) {
      for (const item of value) {
        headers.append(name, item);
      }
    } else if (value !== undefined) {
      headers.set(name, value);
    }
  }
  return headers;
}

function responseCanHaveBody(method: string, status: number): boolean {
  return (
    method !== "HEAD" && status !== 204 && status !== 205 && status !== 304
  );
}

function outgoingRequestHeaders(headers: Headers): Record<string, string> {
  return Object.fromEntries(headers);
}

function dnsErrorCode(reason: unknown): string | null {
  if (
    !(reason instanceof Error) ||
    !("code" in reason) ||
    typeof reason.code !== "string"
  ) {
    return null;
  }
  return reason.code;
}

interface DnsFamilyLookup {
  readonly addresses: readonly string[];
  readonly transientError: unknown;
}

function classifyDnsFamilyLookup(
  answer: PromiseSettledResult<string[]>,
): DnsFamilyLookup {
  if (answer.status === "fulfilled") {
    return { addresses: answer.value, transientError: null };
  }
  const code = dnsErrorCode(answer.reason);
  if (code !== null && TRANSIENT_DNS_ERROR_CODES.includes(code)) {
    return { addresses: [], transientError: answer.reason };
  }
  if (code === null || !MISSING_DNS_RECORD_CODES.includes(code)) {
    throw new McpOAuthUnsafeUrlError();
  }
  return { addresses: [], transientError: null };
}

async function validateObservedPublicDestination(
  url: URL,
  signal: AbortSignal,
): Promise<4 | 6 | undefined> {
  signal.throwIfAborted();
  const validate = (base: string) => {
    return validateBaseUrlHostPolicy({
      base,
      serviceName: "Custom connector network request",
      hostPolicy: { kind: "publicDestination" },
    });
  };
  validate(url.origin);
  if (
    url.hostname.startsWith("[") ||
    /^\d+\.\d+\.\d+\.\d+$/u.test(url.hostname)
  ) {
    return undefined;
  }
  const lookup = await settle(
    Promise.allSettled([resolve4(url.hostname), resolve6(url.hostname)]),
    signal,
  );
  if (!lookup.ok) {
    throw lookup.error;
  }
  const ipv4 = classifyDnsFamilyLookup(lookup.value[0]);
  const ipv6 = classifyDnsFamilyLookup(lookup.value[1]);
  const addresses = [...ipv4.addresses, ...ipv6.addresses];
  if (addresses.length === 0) {
    const transientError = ipv4.transientError ?? ipv6.transientError;
    if (transientError !== null) {
      throw transientError;
    }
    throw new McpOAuthUnsafeUrlError();
  }
  for (const address of addresses) {
    validate(`https://${address.includes(":") ? `[${address}]` : address}`);
  }
  signal.throwIfAborted();
  // When one address family failed with a transient DNS error (e.g. AAAA SERVFAIL
  // on an IPv4-only host), pin the outbound request to the verified family so the
  // transport cannot dial an unvalidated address family.
  if (ipv4.addresses.length > 0 && ipv6.transientError !== null) {
    return 4;
  }
  if (ipv6.addresses.length > 0 && ipv4.transientError !== null) {
    return 6;
  }
  return undefined;
}

type CompressedContentEncoding = "gzip" | "deflate" | "br";
type SupportedContentEncoding =
  CompressedContentEncoding | "identity" | "unsupported";

function responseContentEncoding(
  raw: string | string[] | undefined,
): SupportedContentEncoding {
  const normalized = (Array.isArray(raw) ? raw.join(",") : (raw ?? ""))
    .trim()
    .toLowerCase();
  if (normalized === "" || normalized === "identity") {
    return "identity";
  }
  if (normalized === "gzip" || normalized === "x-gzip") {
    return "gzip";
  }
  if (normalized === "deflate") {
    return "deflate";
  }
  if (normalized === "br") {
    return "br";
  }
  return "unsupported";
}

function isCompressedEncoding(
  encoding: SupportedContentEncoding,
): encoding is CompressedContentEncoding {
  return encoding === "gzip" || encoding === "deflate" || encoding === "br";
}

function isEventStreamResponse(status: number, headers: Headers): boolean {
  if (status !== 200) {
    return false;
  }
  const contentType = headers.get("content-type") ?? "";
  const mediaType = contentType.split(";")[0]?.trim().toLowerCase();
  return mediaType === "text/event-stream";
}

function decodeBufferedBody(
  wireBody: Buffer,
  encoding: CompressedContentEncoding,
  onDone: (error: Error | null, decoded?: Buffer) => void,
): void {
  const options = { maxOutputLength: MCP_OAUTH_MAX_RESPONSE_BYTES };
  if (encoding === "gzip") {
    gunzip(wireBody, options, onDone);
  } else if (encoding === "deflate") {
    inflate(wireBody, options, onDone);
  } else {
    brotliDecompress(wireBody, options, onDone);
  }
}

function createDecodedResponseStream(
  response: IncomingMessage,
  encoding: SupportedContentEncoding,
): Readable {
  if (!isCompressedEncoding(encoding)) {
    return response;
  }
  const decoder =
    encoding === "gzip"
      ? createGunzip()
      : encoding === "deflate"
        ? createInflate()
        : createBrotliDecompress();
  let compressedBytes = 0;
  response.on("data", (chunk: Buffer) => {
    compressedBytes += chunk.byteLength;
    if (compressedBytes > MCP_OAUTH_MAX_RESPONSE_BYTES) {
      const error = new Error("MCP OAuth response is too large");
      response.destroy();
      decoder.destroy(error);
    }
  });
  response.on("error", (error) => {
    if (!decoder.destroyed) {
      decoder.destroy(error);
    }
  });
  response.on("aborted", () => {
    if (!decoder.destroyed) {
      decoder.destroy(new Error("MCP OAuth response was aborted"));
    }
  });
  response.pipe(decoder);
  return decoder;
}

function createBoundedEventStream(
  response: IncomingMessage,
  decodedStream: Readable,
  signal: AbortSignal,
): ReadableStream<Uint8Array> {
  let responseBytes = 0;
  let closed = false;
  let cleanupAbort = () => {};

  const destroyStreams = (error?: Error) => {
    cleanupAbort();
    if (!decodedStream.destroyed) {
      decodedStream.destroy(error);
    }
    if (!response.destroyed) {
      response.destroy(error);
    }
  };

  return new ReadableStream<Uint8Array>({
    start(controller) {
      const fail = (error: unknown) => {
        if (closed) {
          return;
        }
        closed = true;
        cleanupAbort();
        controller.error(error);
        destroyStreams();
      };
      const onAbort = () => {
        fail(signal.reason);
      };
      if (signal.aborted) {
        onAbort();
        return;
      }
      signal.addEventListener("abort", onAbort, { once: true });
      cleanupAbort = () => {
        signal.removeEventListener("abort", onAbort);
      };

      decodedStream.on("data", (chunk: Buffer) => {
        if (closed) {
          return;
        }
        responseBytes += chunk.byteLength;
        if (responseBytes > MCP_OAUTH_MAX_RESPONSE_BYTES) {
          fail(new Error("MCP OAuth response is too large"));
          return;
        }
        controller.enqueue(new Uint8Array(Buffer.from(chunk)));
      });
      decodedStream.on("end", () => {
        if (closed) {
          return;
        }
        closed = true;
        cleanupAbort();
        controller.close();
      });
      decodedStream.on("error", (error) => {
        fail(error);
      });
      if (decodedStream === response) {
        response.on("aborted", () => {
          fail(new Error("MCP OAuth response was aborted"));
        });
      }
    },
    cancel() {
      closed = true;
      destroyStreams();
    },
  });
}

function responseHeaderByteLength(
  rawHeaders: IncomingMessage["headers"],
): number {
  return Object.entries(rawHeaders).reduce((total, [name, value]) => {
    return (
      total +
      Buffer.byteLength(name) +
      Buffer.byteLength(
        Array.isArray(value) ? value.join(", ") : (value ?? ""),
      ) +
      4
    );
  }, 0);
}

function collectBoundedResponse(
  args: {
    readonly response: IncomingMessage;
    readonly method: SerializedRequest["method"];
    readonly settleOutcome: (outcome: RequestOutcome) => void;
    readonly isSettled: () => boolean;
  },
  signal: AbortSignal,
): void {
  const { response, method, settleOutcome, isSettled } = args;
  if (responseHeaderByteLength(response.headers) > MCP_OAUTH_MAX_HEADER_BYTES) {
    const error = new Error("MCP OAuth response headers are too large");
    settleOutcome({ ok: false, error });
    response.destroy();
    return;
  }
  const status = response.statusCode ?? 502;
  if (status < 200 || status > 599) {
    const error = new Error("MCP OAuth response status is invalid");
    settleOutcome({ ok: false, error });
    response.destroy();
    return;
  }
  const headers = responseHeaders(response.headers);
  if (!responseCanHaveBody(method, status)) {
    response.resume();
    settleOutcome({
      ok: true,
      response: new Response(null, {
        status,
        statusText: response.statusMessage,
        headers,
      }),
    });
    return;
  }
  const encoding = responseContentEncoding(
    response.headers["content-encoding"],
  );
  const compressed = isCompressedEncoding(encoding);
  if (compressed) {
    headers.delete("content-encoding");
    headers.delete("content-length");
  }
  if (isEventStreamResponse(status, headers)) {
    const decodedStream = createDecodedResponseStream(response, encoding);
    settleOutcome({
      ok: true,
      response: new Response(
        createBoundedEventStream(response, decodedStream, signal),
        { status, statusText: response.statusMessage, headers },
      ),
    });
    return;
  }
  const chunks: Buffer[] = [];
  let wireBytes = 0;
  response.on("data", (chunk: Buffer) => {
    if (isSettled()) {
      return;
    }
    wireBytes += chunk.byteLength;
    if (wireBytes > MCP_OAUTH_MAX_RESPONSE_BYTES) {
      const error = new Error("MCP OAuth response is too large");
      settleOutcome({ ok: false, error });
      response.destroy();
      return;
    }
    chunks.push(Buffer.from(chunk));
  });
  response.on("error", (error) => {
    settleOutcome({ ok: false, error });
  });
  response.on("aborted", () => {
    settleOutcome({
      ok: false,
      error: new Error("MCP OAuth response was aborted"),
    });
  });
  response.on("end", () => {
    if (isSettled()) {
      return;
    }
    const wireBody = Buffer.concat(chunks);
    if (!compressed || wireBody.byteLength === 0) {
      settleOutcome({
        ok: true,
        response: new Response(wireBody, {
          status,
          statusText: response.statusMessage,
          headers,
        }),
      });
      return;
    }
    decodeBufferedBody(wireBody, encoding, (error, decodedBody) => {
      if (isSettled() || signal.aborted) {
        return;
      }
      if (error || decodedBody === undefined) {
        settleOutcome({
          ok: false,
          error: error ?? new Error("MCP OAuth response decompression failed"),
        });
        return;
      }
      settleOutcome({
        ok: true,
        response: new Response(decodedBody, {
          status,
          statusText: response.statusMessage,
          headers,
        }),
      });
    });
  });
}

async function boundedRequest(
  url: URL,
  requestData: SerializedRequest,
  signal: AbortSignal,
  family?: 4 | 6,
): Promise<Response> {
  signal.throwIfAborted();
  // The caller owns the original abort reason (including TimeoutError).
  // Resolve that reason as an observed request outcome so the request-local
  // deferred never reports an expected timeout as an unhandled background
  // failure, while upstream classification still receives the original error.
  const deferredOwner = new AbortController();
  const deferred = createDeferredPromise<RequestOutcome>(deferredOwner.signal);
  const settleOutcome = (outcome: RequestOutcome) => {
    if (!deferred.settled()) {
      deferred.resolve(outcome);
    }
  };
  const settleDeferredFromAbort = () => {
    settleOutcome({ ok: false, error: signal.reason });
  };
  if (signal.aborted) {
    settleDeferredFromAbort();
  } else {
    signal.addEventListener("abort", settleDeferredFromAbort, { once: true });
  }
  return await (async () => {
    // Cloudflare Workers' nodejs_compat node:https throws ERR_OPTION_NOT_IMPLEMENTED
    // on `maxHeaderSize`; collectBoundedResponse enforces the 16 KiB header cap.
    const request = httpsRequest(
      url,
      {
        agent: false,
        method: requestData.method,
        headers: outgoingRequestHeaders(requestData.headers),
        signal,
        ...(family ? { family } : {}),
      },
      (response) => {
        collectBoundedResponse(
          {
            response,
            method: requestData.method,
            settleOutcome,
            isSettled: () => {
              return deferred.settled();
            },
          },
          signal,
        );
      },
    );
    request.on("error", (error) => {
      settleOutcome({ ok: false, error });
    });
    request.end(requestData.body);
    const outcome = await deferred.promise;
    if (!outcome.ok) {
      throw outcome.error;
    }
    return outcome.response;
  })().finally(() => {
    signal.removeEventListener("abort", settleDeferredFromAbort);
    if (!deferred.settled()) {
      deferredOwner.abort(
        new DOMException("MCP OAuth request aborted", "AbortError"),
      );
    }
  });
}

function redirectLocation(response: Response): string | null {
  return REDIRECT_STATUSES.some((status) => {
    return status === response.status;
  })
    ? response.headers.get("location")
    : null;
}

export type McpOAuthNetworkAdmission = (
  request: { readonly url: URL; readonly method: string },
  signal: AbortSignal,
) => Promise<Readonly<Record<string, string>>>;

export function createMcpOAuthSafeFetch(
  admitNetwork?: McpOAuthNetworkAdmission,
): FetchLike {
  return async (input, init) => {
    const signal = new Request(input, init).signal;
    const requestData = serializedRequest(init);
    let url = allowedUrl(input);
    let redirectCount = 0;

    while (true) {
      let pinnedFamily: 4 | 6 | undefined;
      if (admitNetwork) {
        requestData.headers.delete("CF-Access-Client-Id");
        requestData.headers.delete("CF-Access-Client-Secret");
        pinnedFamily = await validateObservedPublicDestination(url, signal);
        const headers = await admitNetwork(
          { url, method: requestData.method },
          signal,
        );
        signal.throwIfAborted();
        for (const [name, value] of Object.entries(headers)) {
          requestData.headers.set(name, value);
        }
      }
      const response = await boundedRequest(
        url,
        requestData,
        signal,
        pinnedFamily,
      );
      // Read-only metadata lookup may legitimately try another well-known URL
      // after 404. This response never reaches a token-error parser; token and
      // registration POST failures remain guarded regardless of status/body.
      const readOnlyNotFound =
        requestData.method !== "POST" && response.status === 404;
      if (
        admitNetwork &&
        requestData.headers.has("CF-Access-Client-Id") &&
        !response.ok &&
        !readOnlyNotFound
      ) {
        // A challenge or OAuth JSON describes an error, not which reverse-proxied
        // layer produced it. Do not let a token parser turn it into app revocation.
        // GET/HEAD redirects retain their ordinary per-hop admission below.
        if (redirectLocation(response) === null) {
          throw new McpOAuthUnattributedResponseError(response);
        }
      }
      const location = redirectLocation(response);
      if (location === null) {
        return response;
      }
      if (requestData.method === "POST") {
        throw new Error("MCP OAuth POST redirects are not allowed");
      }
      if (redirectCount === MCP_OAUTH_MAX_REDIRECTS) {
        throw new Error("MCP OAuth response has too many redirects");
      }
      for (const name of REDIRECT_SENSITIVE_HEADERS) {
        requestData.headers.delete(name);
      }
      url = allowedUrl(new URL(location, url));
      redirectCount += 1;
    }
  };
}

export const mcpOAuthSafeFetch = createMcpOAuthSafeFetch();
