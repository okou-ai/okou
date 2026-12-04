import { command, state } from "ccstate";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import {
  authenticatedSessionKey$,
  authenticatedSessionGuard$,
} from "../../auth.ts";
import { updateUserPreferenceWithOptions$ } from "./user-preferences.ts";

const pending$ = state<{
  sessionKey: string;
  save: Promise<void>;
} | null>(null);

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
    const previous = get(pending$);
    const save = (async () => {
      if (previous?.sessionKey === sessionKey) {
        await Promise.allSettled([previous.save]);
      }
      const assertCurrent = await guard;
      signal.throwIfAborted();
      assertCurrent();
      await set(
        updateUserPreferenceWithOptions$,
        { presentationFormat: format },
        {
          assertCurrent,
          showErrorToast: false,
        },
        signal,
      );
    })();
    set(pending$, { sessionKey, save });
    using _pending = {
      [Symbol.dispose]() {
        if (get(pending$)?.save === save) {
          set(pending$, null);
        }
      },
    };
    await Promise.allSettled([save]);
    signal.throwIfAborted();
  },
);
