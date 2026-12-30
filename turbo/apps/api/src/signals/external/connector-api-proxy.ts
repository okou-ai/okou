import type { ConnectorAccountProxyBody } from "@okouai/api-contracts/contracts/connector-accounts";

// Hold the possible start of a reflected bearer across chunk boundaries.
// The response can be streamed without buffering a whole provider payload.
function protectToken(token: string) {
  const secret = Buffer.from(token);
  let tail = Buffer.alloc(0);
  return new TransformStream<Uint8Array, Uint8Array>({
    transform(chunk, controller) {
      const bytes = Buffer.concat([tail, chunk]);
      if (bytes.includes(secret)) {
        throw new Error("Provider echoed protected credentials");
      }
      const end = Math.max(0, bytes.length - secret.length + 1);
      if (end > 0) {
        controller.enqueue(bytes.subarray(0, end));
      }
      tail = bytes.subarray(end);
    },
    flush(controller) {
      if (tail.length) {
        controller.enqueue(tail);
      }
    },
  });
}

export async function sendConnectorApiRequest(
  url: URL,
  { method, body }: ConnectorAccountProxyBody,
  token: string,
  signal: AbortSignal,
): Promise<Response> {
  const response = await fetch(url, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      "User-Agent": "Okou",
      ...(body !== undefined && { "Content-Type": "application/json" }),
    },
    body: JSON.stringify(body),
    redirect: "manual",
    credentials: "omit",
    signal,
  });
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
  return new Response(response.body?.pipeThrough(protectToken(token)), {
    status: response.status,
    headers,
  });
}
