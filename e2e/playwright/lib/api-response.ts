// Only reviewed diagnostics may reach CI. SDK errors, fetch causes and JSON
// parser messages can contain credentials, Checkout URLs or response bodies.
export class RunnerApiError extends Error {}

export function previewHeaders(bypassSecret?: string): Headers {
  const headers = new Headers({ "Content-Type": "application/json" });
  if (bypassSecret) {
    headers.set("x-vercel-protection-bypass", bypassSecret);
  }
  return headers;
}

export async function requestApi(
  operation: string,
  url: URL | string,
  init: RequestInit,
): Promise<Response> {
  const response = await fetch(url, {
    ...init,
    redirect: "error",
    signal: AbortSignal.timeout(30_000),
  }).catch(() => {
    throw new RunnerApiError(`${operation} request failed`);
  });
  if (!response.ok) {
    await response.body?.cancel();
    const retryAfter = response.headers.get("retry-after");
    const requestId = new Headers(init.headers).get("x-client-request-id");
    throw new RunnerApiError(
      [
        `${operation} failed with HTTP ${response.status}`,
        `request_id=${requestId ?? "unavailable"}`,
        `retry_after=${retryAfter && /^\d{1,8}$/.test(retryAfter) ? retryAfter : "unavailable"}`,
      ].join("; "),
    );
  }
  return response;
}

export async function requestJson(
  operation: string,
  url: URL | string,
  init: RequestInit,
): Promise<unknown> {
  const response = await requestApi(operation, url, init);
  try {
    return await response.json();
  } catch {
    throw new RunnerApiError(`${operation} returned invalid JSON`);
  }
}

export function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
