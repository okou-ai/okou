import { CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import type { HttpMethod } from "@okouai/api-contracts/contracts/trpc-contract";
import { AWS_S3_PERMISSION_HEADER_NAMES } from "@okouai/connectors/firewall-expander";
import type { FirewallAwsDiagnosticContext } from "@okouai/connectors/firewall-rule-matcher";
import type { FirewallApi } from "@okouai/connectors/firewall-types";
import { AwsV4Signer } from "aws4fetch";
import type { resolveTemplates } from "../services/agent-webhook-firewall-auth.service";
import { validateObservedPublicDestination } from "../services/mcp-oauth-safe-fetch.service";
import { matchesConnectorContentType } from "./connector-api-request";

type ResolvedAuth = ReturnType<typeof resolveTemplates>;

// Each fetch owns its framing. The returned body may already be decoded.
const TRANSPORT_HEADERS = Object.freeze([
  "connection",
  "content-encoding",
  "content-length",
  "keep-alive",
  "set-cookie",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
  "via",
]);

const REQUEST_OVERRIDES = Object.freeze([
  "accept-encoding",
  "expect",
  "forwarded",
  "host",
  "x-amz-content-sha256",
  "x-amz-date",
  "x-http-method",
  "x-http-method-override",
  "x-method-override",
  "x-original-url",
  "x-rewrite-url",
]);

function isTransportHeader(name: string): boolean {
  return TRANSPORT_HEADERS.includes(name) || name.startsWith("proxy-");
}

function isProxyControlledRequestHeader(name: string): boolean {
  return (
    isTransportHeader(name) ||
    REQUEST_OVERRIDES.includes(name) ||
    name.startsWith("x-forwarded-")
  );
}

export function connectorRequestHeaders(
  api: FirewallApi,
  headers: Headers,
  hasBody: boolean,
): Headers | null {
  // Templates may supply credentials and fixed business headers, but cannot
  // change the authorized destination, method or framing after the check.
  for (const [key, value] of Object.entries(api.auth.headers ?? {})) {
    const name = key.toLowerCase();
    if (isProxyControlledRequestHeader(name)) {
      return null;
    }
    if (
      hasBody &&
      name === "content-type" &&
      !matchesConnectorContentType(headers.get(name), value)
    ) {
      return null;
    }
  }

  const outbound = new Headers();
  for (const [name, value] of headers) {
    if (
      isProxyControlledRequestHeader(name) ||
      name === "cookie" ||
      name === "origin" ||
      /^(?:cf|sec|x-okou)-/u.test(name) ||
      /(?:^|-)(?:authorization|api-key|apikey|token|credential|signature)$/u.test(
        name,
      ) ||
      (name === "x-amz-target" && !api.auth.awsSigv4)
    ) {
      return null;
    }
    // Only representation metadata may cross a private auth.base rewrite.
    if (!api.auth.base || name === "content-type") {
      outbound.set(name, value);
    }
  }
  if (!outbound.has("user-agent")) {
    outbound.set("User-Agent", "Okou");
  }
  return outbound;
}

// Let the signer infer the service from the exact host and target before
// reading account credentials. No signature or request is made at this stage.
export function awsRequestContext(
  url: URL,
  headers: Headers,
  formActions: readonly (string | File)[],
): FirewallAwsDiagnosticContext | null {
  const actions = [...url.searchParams.getAll("Action"), ...formActions];
  const [action] = actions;
  if (
    actions.length > 1 ||
    (action !== undefined && typeof action !== "string")
  ) {
    return null;
  }
  const { service } = new AwsV4Signer({
    url: url.href,
    headers,
    accessKeyId: "",
    secretAccessKey: "",
  });
  return {
    sigv4Service: service,
    action,
    target: headers.get("x-amz-target") ?? undefined,
    query: [...url.searchParams].map(([key, value]) => {
      return {
        key,
        value: value || undefined,
      };
    }),
    headerNames: AWS_S3_PERMISSION_HEADER_NAMES.filter((name) => {
      return headers.has(name);
    }),
  };
}

// KMP keeps the longest credential prefix at the end of the stream without
// rescanning earlier chunks or losing overlapping matches.
function credentialMatcher(value: string) {
  const secret = Buffer.from(value);
  const prefix = new Uint32Array(secret.length);
  function advance(length: number, byte: number) {
    while (length > 0 && secret[length] !== byte) {
      length = prefix[length - 1]!;
    }
    return secret[length] === byte ? length + 1 : 0;
  }
  for (let i = 1; i < secret.length; i++) {
    prefix[i] = advance(prefix[i - 1]!, secret[i]!);
  }

  let matched = 0;
  return (chunk: Uint8Array) => {
    const start = matched === 0 ? chunk.indexOf(secret[0]!) : 0;
    if (start === -1) {
      return 0;
    }
    for (let i = start; i < chunk.length; i++) {
      matched = advance(matched, chunk[i]!);
      if (matched === secret.length) {
        throw new Error("Provider echoed protected credentials");
      }
    }
    return matched;
  };
}

function credentialVariants(values: readonly string[]) {
  const protectedValues = new Set<string>();
  for (const value of values) {
    if (!value) {
      continue;
    }
    protectedValues.add(value);
    protectedValues.add(encodeURIComponent(value));
    // A provider can include the serialized query in a pagination URL or
    // reflect a decoded field inside a JSON string.
    protectedValues.add(new URLSearchParams({ "": value }).toString().slice(1));
    protectedValues.add(JSON.stringify(value).slice(1, -1));
  }
  return [...protectedValues];
}

function protectCredentials(values: readonly string[]) {
  const matchers = values.map(credentialMatcher);
  let tail = Buffer.alloc(0);
  return new TransformStream<Uint8Array, Uint8Array>({
    transform(chunk, controller) {
      let overlap = 0;
      for (const match of matchers) {
        overlap = Math.max(overlap, match(chunk));
      }
      // Release complete events immediately, even if the provider stays idle.
      const bytes = tail.length ? Buffer.concat([tail, chunk]) : chunk;
      const end = bytes.length - overlap;
      if (end > 0) {
        controller.enqueue(bytes.subarray(0, end));
      }
      tail = Buffer.from(bytes.subarray(end));
    },
    flush(controller) {
      if (tail.length) {
        controller.enqueue(tail);
      }
    },
  });
}

async function authDestination(
  url: URL,
  auth: ResolvedAuth,
  relativePath: string,
  signal: AbortSignal,
) {
  if (auth.base) {
    // The registered virtual base is replaced by the catalog's private
    // destination. Only the already authorized relative path is appended.
    const target = new URL(auth.base);
    if (
      target.protocol !== "https:" ||
      target.username ||
      target.password ||
      target.hash
    ) {
      throw new Error("Invalid connector destination");
    }
    if (
      target.origin !== url.origin &&
      (await validateObservedPublicDestination(target, signal)) !== undefined
    ) {
      throw new Error("Provider destination unavailable");
    }
    if (relativePath !== "/") {
      target.pathname = target.pathname.replace(/\/$/u, "") + relativePath;
    }
    const existing = new Set(target.searchParams.keys());
    for (const [key, value] of url.searchParams) {
      if (existing.has(key)) {
        throw new Error("Conflicting provider query");
      }
      target.searchParams.append(key, value);
    }
    url = target;
  }
  for (const [key, value] of Object.entries(auth.query ?? {})) {
    url.searchParams.set(key, value);
  }
  return url;
}

interface PreparedConnectorApiRequest {
  readonly request: Request;
  readonly redact: readonly string[];
}

export async function prepareConnectorApiRequest(
  {
    url: destination,
    api,
    relativePath,
    headers: outbound,
    method,
  }: {
    url: URL;
    api: FirewallApi;
    relativePath: string;
    headers: Headers;
    method: HttpMethod;
  },
  body: ArrayBuffer | ReadableStream<Uint8Array> | null,
  auth: ResolvedAuth,
  credentials: readonly string[],
  signal: AbortSignal,
): Promise<PreparedConnectorApiRequest> {
  const url = await authDestination(
    new URL(destination),
    auth,
    relativePath,
    signal,
  );
  const redact = [...credentials];
  for (const [name, value] of Object.entries(auth.headers)) {
    outbound.set(name, value);
    if (api.auth.headers?.[name] !== value && /^Basic /iu.test(value)) {
      redact.push(value.replace(/^Basic /iu, ""));
    }
  }
  const signed = auth.awsSigv4
    ? await new AwsV4Signer({
        ...auth.awsSigv4,
        method,
        url: url.href,
        headers: outbound,
        body,
      }).sign()
    : null;
  if (signed) {
    redact.push(signed.headers.get("Authorization")!);
  }
  signal.throwIfAborted();
  const request = new Request(url, {
    method,
    headers: signed?.headers ?? outbound,
    body,
    ...(body instanceof ReadableStream ? { duplex: "half" } : {}),
    redirect: "manual",
    credentials: "omit",
    signal,
  });
  return { request, redact };
}

// The provider controls the representation and its business metadata. It
// cannot configure the Okou origin, authenticate a browser or redirect a POST.
const ORIGIN_HEADERS = Object.freeze([
  "*",
  "accept-ch",
  "alt-svc",
  "authentication-info",
  "cdn-cache-control",
  "clear-site-data",
  "cookie",
  "critical-ch",
  "document-policy",
  "expires",
  "nel",
  "origin-agent-cluster",
  "origin-trial",
  "permissions-policy",
  "referrer-policy",
  "refresh",
  "report-to",
  "reporting-endpoints",
  "service-worker-allowed",
  "set-cookie2",
  "strict-transport-security",
  "vary",
  "www-authenticate",
]);

function connectorResponseHeaders(
  response: Response,
  credentials: readonly string[],
) {
  const connection = new Set(
    response.headers
      .get("connection")
      ?.toLowerCase()
      .split(",")
      .map((name) => {
        return name.trim();
      }),
  );
  const headers = new Headers();
  for (const [key, value] of response.headers) {
    const name = key.toLowerCase();
    if (
      isTransportHeader(name) ||
      connection.has(name) ||
      ORIGIN_HEADERS.includes(name) ||
      /^(?:access-control|cf|content-security-policy|cross-origin|sec|x-accel|x-okou)-/u.test(
        name,
      ) ||
      /(?:^|-)(?:authorization|api-key|apikey|credential|secret|signature|(?:access|api|auth|refresh|security|session)-token)$/u.test(
        name,
      ) ||
      (name === "location" &&
        response.status >= 300 &&
        response.status < 400) ||
      credentials.some((secret) => {
        return value.includes(secret) || name.includes(secret.toLowerCase());
      })
    ) {
      continue;
    }
    headers.set(name, value);
  }
  // Edge compression can weaken a strong ETag (RFC 9110 §8.8.3).
  // Check the original coding because the proxy drops Content-Encoding.
  const encoding = response.headers.get("content-encoding");
  const etag = headers.get("etag");
  const preserveStrongEtag =
    (encoding === null || encoding.toLowerCase() === "identity") &&
    etag !== null &&
    /^"[\x21\x23-\x7e\x80-\xff]*"$/u.test(etag);
  headers.set(CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER, "upstream");
  headers.set(
    "Cache-Control",
    preserveStrongEtag ? "no-store, no-transform" : "no-store",
  );
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set(
    "Content-Security-Policy",
    "sandbox; default-src 'none'; form-action 'none'",
  );
  return headers;
}

export async function sendConnectorApiRequest({
  request,
  redact,
}: PreparedConnectorApiRequest): Promise<Response> {
  const response = await fetch(request);
  const credentials = credentialVariants(redact);
  return new Response(
    response.body?.pipeThrough(protectCredentials(credentials)),
    {
      status: response.status,
      headers: connectorResponseHeaders(response, credentials),
    },
  );
}
