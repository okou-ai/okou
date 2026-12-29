import { timeout } from "signal-timers";
import { now } from "../lib/time.ts";

const MAX_TIMEOUT_MS = 2_147_483_647;

/** Browser timers overflow beyond about 25 days. Recheck the clock on wake. */
export function onExpiry(
  expiresAt: number,
  callback: () => void,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const remaining = expiresAt - now();
  if (!(remaining > 0)) {
    callback();
    return;
  }
  timeout(
    () => {
      onExpiry(expiresAt, callback, signal);
    },
    Math.min(MAX_TIMEOUT_MS, remaining),
    { signal },
  );
}
