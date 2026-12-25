import pLimit from "p-limit";
import { command, computed } from "ccstate";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import {
  authenticatedSessionKey$,
  authenticatedSessionGuard$,
} from "../../auth.ts";
import { updateUserPreferenceWithOptions$ } from "./user-preferences.ts";

// Serialize writes per signed-in session. Each caller owns its own rejection.
const writes$ = computed((get) => {
  get(authenticatedSessionKey$);
  return pLimit(1);
});

export const updatePresentationFormat$ = command(
  async (
    { get, set },
    format: PresentationOutputFormat,
    signal: AbortSignal,
  ) => {
    const sessionKey = get(authenticatedSessionKey$);
    if (!sessionKey) {
      return;
    }
    const guard = get(authenticatedSessionGuard$);
    await get(writes$)(async () => {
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
