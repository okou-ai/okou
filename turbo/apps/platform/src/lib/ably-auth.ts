import type { AuthOptions } from "ably";
import {
  detach,
  isRecord,
  jsonParseOr,
  Reason,
  throwIfAbort,
} from "../signals/utils.ts";

type AuthCallback = NonNullable<AuthOptions["authCallback"]>;

// This is a cache key check only. Ably verifies the signature and enforces
// permissions. If the Worker used another member's cookie, fetch a new JWT.
export function matchesRealtimePrefetch(
  body: unknown,
  { userId, orgId }: { userId: string; orgId: string },
): boolean {
  if (!isRecord(body) || typeof body.token !== "string") {
    return false;
  }
  const parts = body.token.split(".");
  const payload = parts[1];
  if (
    parts.length !== 3 ||
    !payload ||
    !/^[\w-]+$/u.test(payload) ||
    payload.length % 4 === 1
  ) {
    return false;
  }
  const claims = jsonParseOr<unknown>(
    atob(payload.replaceAll("-", "+").replaceAll("_", "/")),
    null,
  );
  if (
    !isRecord(claims) ||
    claims["x-ably-clientId"] !== userId ||
    typeof claims["x-ably-capability"] !== "string"
  ) {
    return false;
  }
  const capabilities = jsonParseOr<unknown>(claims["x-ably-capability"], null);
  const operations =
    isRecord(capabilities) && capabilities[`user-org:${userId}:${orgId}`];
  return Array.isArray(operations) && operations.includes("subscribe");
}

/** Delegate token renewal timing, retries, and serialization to the Ably SDK. */
export function createAblyAuthCallback(
  fetchToken: () => Promise<string>,
  signal: AbortSignal,
): AuthCallback {
  async function authenticate(callback: Parameters<AuthCallback>[1]) {
    signal.throwIfAborted();
    const request = { token: fetchToken() };
    const [result] = await Promise.allSettled([request.token]);
    signal.throwIfAborted();
    if (result.status === "rejected") {
      const error: unknown = result.reason;
      throwIfAbort(error);
      callback(error instanceof Error ? error.message : String(error), null);
      return;
    }
    callback(null, result.value);
  }

  return (_params, callback) => {
    detach(authenticate(callback), Reason.DomCallback, "ably-auth");
  };
}
