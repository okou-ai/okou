import type { ImagePreviewMode } from "@okouai/api-contracts/contracts/user-preferences";
import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "./auth.ts";
import { imagePreviewModeEnabled$ } from "./external/feature-switch.ts";
import {
  savedImagePreviewMode$,
  updateUserPreference$,
} from "./okou-page/settings/user-preferences.ts";
import { throttleCommand } from "./utils.ts";

export type { ImagePreviewMode };

// Open immediately, even while a previous choice is still being saved.
const pendingMode$ = state<{ session: string; mode: ImagePreviewMode } | null>(
  null,
);

export const imagePreviewMode$ = computed((get) => {
  if (!get(imagePreviewModeEnabled$)) {
    return null;
  }
  const pending = get(pendingMode$);
  return pending && pending.session === get(authenticatedSessionKey$)
    ? pending.mode
    : get(savedImagePreviewMode$);
});

// Serialize writes per session and keep only the latest queued choice.
const saveMode$ = throttleCommand(
  command(
    (
      { get, set },
      session: string,
      mode: ImagePreviewMode,
      signal: AbortSignal,
    ) => {
      if (session !== get(authenticatedSessionKey$)) {
        throw new DOMException("Authenticated session changed", "AbortError");
      }
      return set(updateUserPreference$, { imagePreviewMode: mode }, signal);
    },
  ),
  0,
  (session) => {
    return session;
  },
);

export const setImagePreviewMode$ = command(
  async ({ get, set }, mode: ImagePreviewMode, signal: AbortSignal) => {
    const session = get(authenticatedSessionKey$);
    if (!session || !get(imagePreviewModeEnabled$)) {
      return;
    }
    const choice = { session, mode };
    set(pendingMode$, choice);
    await set(saveMode$, session, mode, signal).finally(() => {
      if (get(pendingMode$) === choice) {
        set(pendingMode$, null);
      }
    });
  },
);
