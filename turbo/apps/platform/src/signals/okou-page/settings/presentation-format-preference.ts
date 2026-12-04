import { command, state } from "ccstate";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import { apiClient$, type ApiClientFactory } from "../../api-client.ts";
import { updateUserPreference$ } from "./user-preferences.ts";

const pending$ = state<{
  client: ApiClientFactory;
  save: Promise<void>;
} | null>(null);

export const updatePresentationFormat$ = command(
  async (
    { get, set },
    format: PresentationOutputFormat,
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$);
    const previous = get(pending$);
    // Preserve selection order when the user switches again during a write.
    const save = (async () => {
      if (previous?.client === client) {
        await previous.save;
      }
      if (!signal.aborted && get(apiClient$) === client) {
        // Saving the default is best effort; the message carries the draft's choice.
        await Promise.allSettled([
          set(updateUserPreference$, { presentationFormat: format }, signal),
        ]);
      }
    })();
    set(pending$, { client, save });
    await save.finally(() => {
      if (get(pending$)?.save === save) {
        set(pending$, null);
      }
    });
  },
);
