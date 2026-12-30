import type { ConnectorAccountProxyBody } from "@okouai/api-contracts/contracts/connector-accounts";
import type { FirewallAwsDiagnosticContext } from "@okouai/connectors/firewall-rule-matcher";
import type { FirewallApi } from "@okouai/connectors/firewall-types";
import { AwsV4Signer } from "aws4fetch";
import type { resolveTemplates } from "../services/agent-webhook-firewall-auth.service";
import { validateObservedPublicDestination } from "../services/mcp-oauth-safe-fetch.service";

type ResolvedAuth = ReturnType<typeof resolveTemplates>;

function requestHeaders(
  { origin, pathname }: URL,
  { method, body, awsTarget }: ConnectorAccountProxyBody,
) {
  const headers = new Headers({ "User-Agent": "Okou" });
  if (body !== undefined) {
    headers.set("Content-Type", "application/json");
  }
  // These APIs require version headers even for reads. Registered header
  // templates are applied last so an explicit version takes precedence.
  if (origin === "https://api.notion.com" && pathname.startsWith("/v1/")) {
    headers.set("Notion-Version", "2026-03-11");
  }
  if (origin === "https://api.anthropic.com" && pathname.startsWith("/v1/")) {
    headers.set("anthropic-version", "2023-06-01");
    if (
      /^\/v1\/(?:agents|environments|sessions|vaults)(?:\/|$)/u.test(pathname)
    ) {
      // Deleting an agent uses a separate, mutually exclusive beta.
      const deleteAgent =
        method === "DELETE" && /^\/v1\/agents\/[^/]+\/?$/u.test(pathname);
      headers.set(
        "anthropic-beta",
        deleteAgent ? "agent-api-2026-03-01" : "managed-agents-2026-04-01",
      );
    }
  }
  if (awsTarget) {
    headers.set("X-Amz-Target", awsTarget);
    headers.set("Content-Type", "application/x-amz-json-1.1");
  }
  return headers;
}

// Let the signer infer the service from the exact host and target before
// reading account credentials. No signature or request is made at this stage.
export function awsRequestContext(
  url: URL,
  input: ConnectorAccountProxyBody,
): FirewallAwsDiagnosticContext {
  const { service } = new AwsV4Signer({
    url: url.href,
    headers: requestHeaders(url, input),
    accessKeyId: "",
    secretAccessKey: "",
  });
  return {
    sigv4Service: service,
    action: url.searchParams.get("Action") ?? undefined,
    target: input.awsTarget,
    query: [...url.searchParams].map(([key, value]) => {
      return {
        key,
        value: value || undefined,
      };
    }),
    headerNames: [],
  };
}

// Keep just the suffix that could begin a reflected credential in the next chunk.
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
  const secrets = [...protectedValues].map((value) => {
    return Buffer.from(value);
  });
  const overlap =
    Math.max(
      1,
      ...secrets.map((secret) => {
        return secret.length;
      }),
    ) - 1;
  let tail = Buffer.alloc(0);
  return new TransformStream<Uint8Array, Uint8Array>({
    transform(chunk, controller) {
      const bytes = Buffer.concat([tail, chunk]);
      if (
        secrets.some((secret) => {
          return bytes.includes(secret);
        })
      ) {
        throw new Error("Provider echoed protected credentials");
      }
      const end = Math.max(0, bytes.length - overlap);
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
  }: { url: URL; api: FirewallApi; relativePath: string },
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
  const outbound = requestHeaders(url, input);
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
