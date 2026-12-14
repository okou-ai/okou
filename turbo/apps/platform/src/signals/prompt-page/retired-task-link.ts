import { command } from "ccstate";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { replaceSearchParams$, searchParams$ } from "../route.ts";

// A retired link may also include an inline prompt. Never execute it or
// overwrite a saved draft when the original task cannot be restored.
export const discardRetiredTaskLink$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  if (!params.has("handoff")) {
    return;
  }
  for (const key of [
    "handoff",
    "prompt",
    "model",
    "template",
    "connector",
    "showcase",
    "skipOnboarding",
    "outputFormats",
  ]) {
    params.delete(key);
  }
  set(replaceSearchParams$, params);
  toast.warning(
    i18n.t(($) => {
      return $.onboarding.handoffUnavailable;
    }),
    { id: "retired-task-link" },
  );
});
