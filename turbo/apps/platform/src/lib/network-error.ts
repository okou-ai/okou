import type { ClientRoute } from "@okouai/api-contracts/client/types";

export function isNetworkRequestError(error: unknown): boolean {
  return (
    error instanceof Error &&
    error.name === "TypeError" &&
    (error.message === "Failed to fetch" ||
      error.message === "Load failed" ||
      error.message.startsWith("NetworkError"))
  );
}

const READ_FAILURE = Symbol("okou.read-failure");

export type ResourceRead =
  | { readonly resource: "locale"; readonly operation: "app" | "clerk" }
  | { readonly resource: "service_status"; readonly operation: "issues" }
  | {
      readonly resource: "snapshot";
      readonly operation:
        "projects" | "chat_threads" | "chat_events" | "artifacts";
    };

/** Keep the observation on the native exception, even across concurrent reads. */
export function markReadFailure(
  error: unknown,
  read:
    ResourceRead | { readonly resource: "api"; readonly route: ClientRoute },
  signal?: AbortSignal,
): void {
  if (!(error instanceof Error) || !isNetworkRequestError(error)) {
    return;
  }
  // A non-extensible error must still propagate unchanged.
  Reflect.defineProperty(error, READ_FAILURE, {
    value: {
      method: read.resource === "api" ? read.route.method : "GET",
      resource: read.resource,
      // The generated route template never contains the expanded parameters.
      operation: read.resource === "api" ? read.route.path : read.operation,
      signal: signal ? (signal.aborted ? "aborted" : "active") : "absent",
      root_aborted: globalThis.window?._okou?.rootSignal.aborted,
    },
  });
}

export function fetchFailureContext(error: unknown) {
  const detail =
    error instanceof Error && READ_FAILURE in error
      ? error[READ_FAILURE]
      : null;
  return typeof detail === "object" && detail !== null ? detail : undefined;
}
