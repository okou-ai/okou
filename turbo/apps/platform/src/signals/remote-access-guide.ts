import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state } from "ccstate";
import { i18n } from "../i18n/index.ts";
import { patchChatThreadDraft$ } from "./chat-page/chat-thread-remote-signals.ts";
import { ensureDraft$ } from "./chat-page/create-chat-thread.ts";
import { startNewChatThreadCreate$ } from "./chat-page/optimistic-chat-thread-page.ts";
import { textToMessageDocument } from "./okou-page/user-message-document-codec.ts";
import { ROUTES } from "./route-paths.ts";
import { detachedNavigateTo$ } from "./route.ts";

const tab$ = state<"start" | "reference">("start");
export const remoteAccessGuideTab$ = computed((get) => {
  return get(tab$);
});
export const selectRemoteAccessGuideTab$ = command(
  ({ set }, tab: "start" | "reference") => {
    return set(tab$, tab);
  },
);

export const openRemoteAccessGuideChat$ = command(
  async ({ set }, prompt: string, signal: AbortSignal) => {
    const { threadId, createResult } = await set(
      startNewChatThreadCreate$,
      {},
      signal,
    );
    await createResult;
    signal.throwIfAborted();

    const draft = set(ensureDraft$, threadId);
    set(draft.setInput$, prompt);
    // Finish the initial save before the editor can issue a newer edit or send.
    const [save] = await Promise.allSettled([
      set(
        patchChatThreadDraft$,
        {
          threadId,
          userMessage: textToMessageDocument(prompt),
          attachments: null,
        },
        signal,
      ),
    ]);
    signal.throwIfAborted();
    if (save.status === "rejected") {
      toast.error(
        i18n.t(($) => {
          return $.remoteAccessGuide.draftSaveFailed;
        }),
      );
    }
    set(detachedNavigateTo$, ROUTES.chat, { pathParams: { threadId } });
  },
);
