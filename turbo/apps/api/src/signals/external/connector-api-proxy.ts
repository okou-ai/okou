import type { ConnectorAccountProxyBody } from "@okouai/api-contracts/contracts/connector-accounts";
import { AWS_S3_PERMISSION_HEADER_NAMES } from "@okouai/connectors/firewall-expander";
import type { FirewallAwsDiagnosticContext } from "@okouai/connectors/firewall-rule-matcher";
import type { FirewallApi } from "@okouai/connectors/firewall-types";
import { AwsV4Signer } from "aws4fetch";
import type { resolveTemplates } from "../services/agent-webhook-firewall-auth.service";
import { validateObservedPublicDestination } from "../services/mcp-oauth-safe-fetch.service";

type ResolvedAuth = ReturnType<typeof resolveTemplates>;

const PROXY_CONTROLLED_HEADERS = Object.freeze([
  "accept-encoding",
  "connection",
  "content-encoding",
  "content-length",
  "expect",
  "forwarded",
  "host",
  "keep-alive",
  "set-cookie",
  "te",
  "trailer",
  "transfer-encoding",
  "upgrade",
  "via",
  "x-amz-content-sha256",
  "x-amz-date",
  "x-http-method",
  "x-http-method-override",
  "x-method-override",
  "x-original-url",
  "x-rewrite-url",
]);

function isProxyControlledHeader(name: string): boolean {
  return (
    PROXY_CONTROLLED_HEADERS.includes(name) ||
    /^(?:proxy|x-forwarded)-/u.test(name)
  );
}

export function connectorRequestHeaders(
  api: FirewallApi,
  { headers, body }: ConnectorAccountProxyBody,
): Headers | null {
  // Templates may supply credentials and fixed business headers, but cannot
  // change the authorized destination, method or framing after the check.
  for (const key of Object.keys(api.auth.headers ?? {})) {
    if (isProxyControlledHeader(key.toLowerCase())) {
      return null;
    }
  }

  const seen = new Set<string>();
  const outbound = new Headers();
  for (const [key, value] of Object.entries(headers ?? {})) {
    const name = key.toLowerCase();
    if (
      seen.has(name) ||
      isProxyControlledHeader(name) ||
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
    seen.add(name);
    // Like mitmproxy, only carry representation metadata over a private
    // auth.base rewrite. This proxy always serializes uncompressed JSON.
    if (!api.auth.base || name === "content-type") {
      outbound.set(name, value);
    }
  }
  if (!outbound.has("user-agent")) {
    outbound.set("User-Agent", "Okou");
  }
  if (body !== undefined && !outbound.has("content-type")) {
    outbound.set("Content-Type", "application/json");
  }
  return outbound;
}

// Let the signer infer the service from the exact host and target before
// reading account credentials. No signature or request is made at this stage.
export function awsRequestContext(
  url: URL,
  headers: Headers,
): FirewallAwsDiagnosticContext {
  const { service } = new AwsV4Signer({
    url: url.href,
    headers,
    accessKeyId: "",
    secretAccessKey: "",
  });
  return {
    sigv4Service: service,
    action: url.searchParams.get("Action") ?? undefined,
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

function protectCredentials(values: readonly string[]) {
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
  const matchers = [...protectedValues].map(credentialMatcher);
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
  }: { url: URL; api: FirewallApi; relativePath: string; headers: Headers },
  input: ConnectorAccountProxyBody,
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
  const { method } = input;
  const body = JSON.stringify(input.body);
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
    redirect: "manual",
    credentials: "omit",
    signal,
  });
  return { request, redact };
}

export async function sendConnectorApiRequest({
  request,
  redact,
}: PreparedConnectorApiRequest): Promise<Response> {
  const response = await fetch(request);
  const contentType = response.headers.get("content-type")?.split(";", 1)[0];
  const headers = new Headers({
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
    "Content-Type":
      contentType?.toLowerCase() === "application/json"
        ? "application/json"
        : "application/octet-stream",
  });
  const retryAfter = response.headers.get("retry-after");
  if (retryAfter && /^\d+$/u.test(retryAfter)) {
    headers.set("Retry-After", retryAfter);
  }
  return new Response(response.body?.pipeThrough(protectCredentials(redact)), {
    status: response.status,
    headers,
  });
}
