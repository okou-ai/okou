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

const GET_FAILURE = Symbol("okou.get-failure");

export type ResourceRead =
  | { readonly resource: "locale"; readonly operation: "app" | "clerk" }
  | { readonly resource: "service_status"; readonly operation: "issues" }
  | {
      readonly resource: "snapshot";
      readonly operation: "projects" | "chat_threads" | "chat_events";
    };

/** Keep the observation on the native exception, even across concurrent GETs. */
export function markGetFailure(
  error: unknown,
  read:
    ResourceRead | { readonly resource: "api"; readonly route: ClientRoute },
  signal?: AbortSignal,
): void {
  if (!(error instanceof Error) || !isNetworkRequestError(error)) {
    return;
  }
  // A non-extensible error must still propagate unchanged.
  Reflect.defineProperty(error, GET_FAILURE, {
    value: {
      method: "GET",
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
    error instanceof Error && GET_FAILURE in error ? error[GET_FAILURE] : null;
  return typeof detail === "object" && detail !== null ? detail : undefined;
}
