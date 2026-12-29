import { setTimeout as delay } from "node:timers/promises";

// Only reviewed diagnostics may reach CI. SDK errors, fetch causes and JSON
// parser messages can contain credentials, Checkout URLs or response bodies.
export class RunnerApiError extends Error {}

interface RunnerRequest extends RequestInit {
  body?: string;
  retryPreview404?: boolean;
}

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
  { retryPreview404, ...init }: RunnerRequest,
): Promise<Response> {
  const signal = AbortSignal.timeout(30_000);
  const backoff = [250, 1000, 2000];
  for (let attempt = 0; ; attempt++) {
    const response = await fetch(url, {
      ...init,
      redirect: "error",
      signal,
    }).catch(() => {
      throw new RunnerApiError(`${operation} request failed`);
    });
    if (response.ok) return response;
    await response.body?.cancel();
    const retryAfter = response.headers.get("retry-after");
    const requestId = new Headers(init.headers).get("x-client-request-id");
    const gateway = response.headers.get("x-vm0-preview-gateway") === "1";
    const json = response.headers
      .get("content-type")
      ?.toLowerCase()
      .includes("json");
    // The gateway can forward an edge 404 before the preview Worker is reachable.
    // The API's own missing-route response is JSON. Keep it visible immediately.
    if (
      retryPreview404 &&
      response.status === 404 &&
      gateway &&
      !json &&
      retryAfter === null &&
      attempt < backoff.length
    ) {
      console.warn(
        `${operation} preview gateway HTTP 404; request_id=${requestId}; retry=${attempt + 1}`,
      );
      await delay(backoff[attempt], undefined, { signal }).catch(() => {
        throw new RunnerApiError(`${operation} request timed out`);
      });
      continue;
    }
    const detail =
      response.status === 404
        ? ` (preview_gateway=${gateway}, json=${json ?? false})`
        : "";
    throw new RunnerApiError(
      [
        `${operation} failed with HTTP ${response.status}${detail}`,
        `request_id=${requestId ?? "unavailable"}`,
        `retry_after=${retryAfter && /^\d{1,8}$/.test(retryAfter) ? retryAfter : "unavailable"}`,
      ].join("; "),
    );
  }
}

export async function requestJson(
  operation: string,
  url: URL | string,
  init: RunnerRequest,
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
