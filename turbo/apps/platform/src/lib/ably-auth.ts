import type {
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import type { AuthOptions } from "ably";
import type { platformRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { detach, Reason, throwIfAbort } from "../signals/utils.ts";
import { accept } from "./accept.ts";

type RealtimeTokenClient = InitClientReturn<
  typeof platformRealtimeTokenContract,
  InitClientArgs
>;

type AuthCallback = NonNullable<AuthOptions["authCallback"]>;

/**
 * Build an Ably `authCallback` that fetches a signed Ably JWT from
 * `GET /api/realtime/token` on every invocation.
 *
 * Ably invokes `authCallback` on the initial connect and again each time it
 * needs to renew the token (our endpoint issues JWTs with a 1 h ttl). Returning
 * a bare JWT string lets the Ably SDK open the WebSocket directly without a
 * separate `requestToken` exchange. On initial page load, the shared API client
 * consumes any one-shot response prefetched by `app-worker`, and subsequent
 * renewals hit `GET /api/realtime/token` over the network.
 *
 * The factory lives outside `signals/` so it can use `detach()` to track
 * the promise (Ably's API is node-style callback, not awaitable) and
 * `try/catch` to bridge that error surface into the callback's error
 * argument — both patterns are restricted inside `signals/`.
 *
 * Connection teardown cancels token acquisition and suppresses the callback.
 */
export function createAblyAuthCallback(
  createClient: () => RealtimeTokenClient,
  rootSignal: AbortSignal,
  onSession?: (session: string | undefined) => void,
): AuthCallback {
  return (_params, callback) => {
    detach(
      (async () => {
        // eslint-disable-next-line no-restricted-syntax -- bridging Ably's node-style auth callback into our promise-based `accept()` helper; justified per eslint.config.js "If genuinely needed (JSON.parse, clipboard, polling), add an inline eslint-disable with justification"
        try {
          rootSignal.throwIfAborted();
          const client = createClient();
          const res = await accept(
            client.get({ fetchOptions: { signal: rootSignal } }),
            [200],
            rootSignal,
          );
          rootSignal.throwIfAborted();
          onSession?.(res.body.rtcSession);
          callback(null, res.body.token);
        } catch (error) {
          throwIfAbort(error);
          rootSignal.throwIfAborted();
          callback(
            error instanceof Error ? error.message : String(error),
            null,
          );
        }
      })(),
      Reason.DomCallback,
      "ably-auth",
    );
  };
}
