import { createDeferredPromise } from "../signals/utils.ts";
import { markReadFailure, type ResourceRead } from "./network-error.ts";
import type {
  StorageUploadContext,
  StorageUploadObservation,
} from "./storage-upload-error.ts";
import { monotonicNow, now } from "./time.ts";

export type FetchResourceOptions = Omit<
  RequestInit,
  "credentials" | "signal"
> & {
  readonly targetAddressSpace?: "loopback" | "local" | "public";
};

/**
 * Read public assets and transfer presigned objects without application auth.
 * API requests belong to apiClient$, which owns auth and response contracts.
 */
export function fetchResource(
  url: string | URL,
  options: FetchResourceOptions,
  signal?: AbortSignal,
): Promise<Response> {
  signal?.throwIfAborted();
  return fetch(url, { ...options, credentials: "omit", signal });
}

/** Named reads never need the target URL in their failure diagnostics. */
export async function fetchStartupResource(
  url: string | URL,
  read: ResourceRead,
  signal?: AbortSignal,
): Promise<Response> {
  const [result] = await Promise.allSettled([fetchResource(url, {}, signal)]);
  if (result.status === "rejected") {
    markReadFailure(result.reason, read, signal);
    throw result.reason;
  }
  return result.value;
}

/** Read a build asset through the current app origin, including preview sessions. */
export function fetchAppAsset(
  url: string,
  signal: AbortSignal,
): Promise<Response> {
  signal.throwIfAborted();
  return fetch(new URL(url, location.href), { mode: "same-origin", signal });
}

function classifyNetwork(
  event: StorageUploadObservation["request_event"],
  status: number,
  online: boolean,
): StorageUploadObservation["network_observation"] {
  if (status > 0) {
    return "http_response";
  }
  if (event === "timeout") {
    return "timeout";
  }
  if (online === false) {
    return "browser_offline";
  }
  // XHR hides both CORS-blocked responses and transport failures behind zero.
  return "no_readable_response";
}

function transferStage(
  status: number,
  sent: boolean,
  bytes: number,
): StorageUploadObservation["transfer_stage"] {
  if (status > 0) {
    return "response_readable";
  }
  if (sent) {
    return "body_sent";
  }
  return bytes > 0 ? "progress_observed" : "no_progress_observed";
}

// Cross-origin storage may expose only a subset of response headers.
function storageRetryDelay(request: XMLHttpRequest): number | undefined {
  if (request.status < 400) {
    return undefined;
  }
  const value = /^retry-after:[ \t]*(.+)$/imu
    .exec(request.getAllResponseHeaders())?.[1]
    ?.trim();
  if (!value) {
    return undefined;
  }
  if (/^\d+$/u.test(value)) {
    return Number(value) * 1000;
  }
  const deadline = /^[a-z]{3},/iu.test(value) ? Date.parse(value) : Number.NaN;
  return Number.isFinite(deadline) ? Math.max(0, deadline - now()) : undefined;
}

/** Transfer a presigned object with native upload progress and no app credentials. */
export async function uploadResource(
  url: string | URL,
  body: Blob,
  headers: Readonly<Record<string, string>>,
  context: StorageUploadContext & {
    readonly attempt: number;
    readonly onProgress?: (bytes: number) => void;
  },
  signal: AbortSignal,
): Promise<StorageUploadObservation> {
  signal.throwIfAborted();
  const target = new URL(url, location.href);
  // XHR cannot omit same-origin cookies, so presigned uploads must be external.
  if (
    target.origin === location.origin ||
    !["http:", "https:"].includes(target.protocol) ||
    target.username ||
    target.password
  ) {
    throw new TypeError("Presigned uploads require an external HTTP URL");
  }
  const startedAt = monotonicNow();
  const request = new XMLHttpRequest();
  let reportedBytes = 0;
  let uploadCompleted = false;
  const uploaded = () => {
    uploadCompleted = true;
  };
  const observe = (
    requestEvent: StorageUploadObservation["request_event"],
  ): StorageUploadObservation => {
    const responseStatus = request.status;
    const online = navigator.onLine;
    return {
      file_id: context.file_id,
      file_size: context.file_size,
      part_number: context.part_number,
      part_count: context.part_count,
      restarted: context.restarted,
      attempt: context.attempt,
      request_event: requestEvent,
      target_origin: target.hostname.endsWith(".r2.cloudflarestorage.com")
        ? "cloudflare_r2"
        : "other",
      target_protocol: target.protocol === "https:" ? "https" : "http",
      network_observation: classifyNetwork(
        requestEvent,
        responseStatus,
        online,
      ),
      upload_completed: uploadCompleted,
      transfer_stage: transferStage(
        responseStatus,
        uploadCompleted,
        reportedBytes,
      ),
      response_status: responseStatus,
      retry_after_ms: storageRetryDelay(request),
      ready_state: request.readyState,
      reported_bytes: reportedBytes,
      total_bytes: body.size,
      elapsed_ms: Math.round(Math.max(0, monotonicNow() - startedAt)),
      timeout_ms: request.timeout,
      online,
      with_credentials: request.withCredentials,
    };
  };
  const progress = (event: ProgressEvent) => {
    reportedBytes = Math.max(reportedBytes, Math.min(body.size, event.loaded));
    if (!signal.aborted) {
      context.onProgress?.(Math.min(body.size, event.loaded));
    }
  };
  request.upload.addEventListener("progress", progress);
  request.upload.addEventListener("load", uploaded);
  request.open("PUT", target.href);
  request.withCredentials = false;
  for (const [name, value] of Object.entries(headers)) {
    request.setRequestHeader(name, value);
  }
  const completion = createDeferredPromise<StorageUploadObservation>(
    { rejection: "owner" },
    signal,
  );
  const loaded = () => {
    if (!completion.settled()) {
      completion.resolve(observe("load"));
    }
  };
  const failed = (event: Event) => {
    if (!completion.settled()) {
      // Like an HTTP status, a terminal transport event is a measured
      // outcome for the PUT retry policy. Aborts remain rejections.
      completion.resolve(
        observe(event.type === "timeout" ? "timeout" : "error"),
      );
    }
  };
  const aborted = () => {
    if (!completion.settled()) {
      completion.reject(new DOMException("Upload cancelled", "AbortError"));
    }
  };
  const cancel = () => {
    request.abort();
  };
  request.addEventListener("load", loaded);
  request.addEventListener("error", failed);
  request.addEventListener("timeout", failed);
  request.addEventListener("abort", aborted);
  signal.addEventListener("abort", cancel, { once: true });
  const send = async () => {
    request.send(body);
    return await completion.promise;
  };
  const result = await send().finally(() => {
    request.removeEventListener("load", loaded);
    request.removeEventListener("error", failed);
    request.removeEventListener("timeout", failed);
    request.removeEventListener("abort", aborted);
    request.upload.removeEventListener("progress", progress);
    request.upload.removeEventListener("load", uploaded);
    signal.removeEventListener("abort", cancel);
    if (!completion.settled()) {
      // A synchronous send error precedes all XHR events. Release the unused
      // observer while the original exception propagates to the caller.
      aborted();
      request.abort();
    }
  });
  signal.throwIfAborted();
  return result;
}
