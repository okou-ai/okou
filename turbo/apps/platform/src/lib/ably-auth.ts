import type {
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import type { AuthOptions } from "ably";
import type { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import {
  createDeferredPromise,
  detach,
  Reason,
  throwIfAbort,
} from "../signals/utils.ts";
import { accept } from "./accept.ts";

type RealtimeTokenClient = InitClientReturn<
  typeof platformRealtimeTokenContract,
  InitClientArgs
>;

type AuthCallback = NonNullable<AuthOptions["authCallback"]>;

// Match Ably's realtimeRequestTimeout so a stalled request cannot block retries.
const AUTH_REQUEST_TIMEOUT_MS = 10_000;

/**
 * The first token can come from app-worker's one-shot prefetch. Later
 * renewals fetch a fresh JWT. Only overlapping calls on this client share
 * work: if a second request fails first, Ably can reject the first caller's
 * pending promise before it has attached its rejection handler.
 */
export function createAblyAuthCallback(
  createClient: () => RealtimeTokenClient,
  rootSignal: AbortSignal,
): AuthCallback {
  let pending: Promise<string> | undefined;

  async function fetchToken(signal: AbortSignal): Promise<string> {
    const res = await accept(
      createClient().get({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    return res.body.token;
  }

  async function authenticate(callback: Parameters<AuthCallback>[1]) {
    rootSignal.throwIfAborted();
    if (!pending) {
      const signal = AbortSignal.any([
        rootSignal,
        AbortSignal.timeout(AUTH_REQUEST_TIMEOUT_MS),
      ]);
      // Clerk's getToken cannot be cancelled. Settle all waiters at the same
      // deadline even if the underlying session read is still pending.
      const aborted = createDeferredPromise<never>(
        { rejection: "owner" },
        signal,
      );
      pending = Promise.race([fetchToken(signal), aborted.promise]);
    }

    const request = pending;
    const [result] = await Promise.allSettled([request]);
    if (pending === request) {
      pending = undefined;
    }
    rootSignal.throwIfAborted();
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
