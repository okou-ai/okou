import type { AuthOptions } from "ably";
import { detach, Reason, throwIfAbort } from "../signals/utils.ts";
import { monotonicNow } from "./time.ts";

type AuthCallback = NonNullable<AuthOptions["authCallback"]>;

// Ably expires its callback after realtimeRequestTimeout (10s by default).
// Its next attempt must not join a token read that outlived that callback.
const TOKEN_SHARE_WINDOW_MS = 10_000;

/**
 * The first token can come from app-worker's one-shot prefetch. Later
 * renewals fetch a fresh JWT. Only overlapping calls on this client share
 * work: if a second request fails first, Ably can reject the first caller's
 * pending promise before it has attached its rejection handler.
 */
export function createAblyAuthCallback(
  fetchToken: () => Promise<string>,
  rootSignal: AbortSignal,
): AuthCallback {
  let pending: { token: Promise<string>; shareUntil: number } | undefined;

  async function authenticate(callback: Parameters<AuthCallback>[1]) {
    rootSignal.throwIfAborted();
    const now = monotonicNow();
    if (!pending || now >= pending.shareUntil) {
      pending = {
        token: fetchToken(),
        shareUntil: now + TOKEN_SHARE_WINDOW_MS,
      };
    }

    const request = pending;
    const [result] = await Promise.allSettled([request.token]);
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
