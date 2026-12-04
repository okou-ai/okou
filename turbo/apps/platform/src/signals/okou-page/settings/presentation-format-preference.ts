import { command, computed, state } from "ccstate";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import { throwIfAbort } from "../../utils.ts";
import { updateUserPreference$ } from "./user-preferences.ts";
import { apiClient$, type ApiClientFactory } from "../../api-client.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../../i18n/index.ts";

const pending$ = state<{
  client: ApiClientFactory;
  save: Promise<boolean>;
} | null>(null);
export const pendingPresentationFormatSave$ = computed((get) => {
  const pending = get(pending$);
  return pending?.client === get(apiClient$) ? pending.save : null;
});

export const updatePresentationFormat$ = command(
  async (
    { get, set },
    format: PresentationOutputFormat,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (get(pendingPresentationFormatSave$)) {
      return;
    }
    const client = get(apiClient$);
    const save = (async () => {
      const [result] = await Promise.allSettled([
        set(updateUserPreference$, { presentationFormat: format }, signal),
      ]);
      signal.throwIfAborted();
      if (result.status === "fulfilled") {
        return true;
      }
      throwIfAbort(result.reason);
      toast.error(
        i18n.t(($) => {
          return $.chat.composer.presentationFormat.saveFailed;
        }),
      );
      return false;
    })();
    set(pending$, { client, save });
    await save.finally(() => {
      if (get(pending$)?.save === save) {
        set(pending$, null);
      }
    });
  },
);
