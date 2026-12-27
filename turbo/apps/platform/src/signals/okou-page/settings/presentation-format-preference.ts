import pLimit, { type LimitFunction } from "p-limit";
import { command, state } from "ccstate";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import {
  authenticatedSessionKey$,
  authenticatedSessionGuard$,
} from "../../auth.ts";
import { updateUserPreferenceWithOptions$ } from "./user-preferences.ts";

// Serialize writes per signed-in session. Each caller owns its own rejection.
const writes$ = state<LimitFunction | null>(null);
export const setupPresentationFormatWrites$ = command(({ get, set }) => {
  const limit = get(authenticatedSessionKey$) ? pLimit(1) : null;
  set(writes$, () => {
    return limit;
  });
});

export const updatePresentationFormat$ = command(
  async (
    { get, set },
    format: PresentationOutputFormat,
    signal: AbortSignal,
  ) => {
    const enqueue = get(writes$);
    if (!enqueue) {
      return;
    }
    const guard = get(authenticatedSessionGuard$);
    await enqueue(async () => {
      const assertCurrent = await guard;
      signal.throwIfAborted();
      assertCurrent();
      await set(
        updateUserPreferenceWithOptions$,
        { presentationFormat: format },
        { assertCurrent, showErrorToast: false },
        signal,
      );
    });
    signal.throwIfAborted();
  },
);
