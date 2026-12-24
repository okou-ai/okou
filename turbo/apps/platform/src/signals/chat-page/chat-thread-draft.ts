import { command, computed, state, type Command } from "ccstate";
import type { ChatThreadDraft } from "@okouai/api-contracts/contracts/chat-threads";
import {
  createRestoredAttachment,
  type DraftSignals,
} from "../okou-page/chat-draft.ts";
import {
  userMessageDraftState,
  type RestoredDraftState,
} from "../okou-page/user-message-document-codec.ts";

export function createThreadDraftLoad(
  readInitial$: Command<Promise<ChatThreadDraft | null>, [AbortSignal]>,
  draft: DraftSignals,
  save$: Command<Promise<void>, [AbortSignal]>,
): Command<Promise<void>, [ChatThreadDraft | undefined, AbortSignal]> {
  const hasLocalDraft$ = computed((get) => {
    return (
      get(draft.hasLocalInput$) ||
      get(draft.attachments$).length > 0 ||
      get(draft.voiceClipIds$).length > 0
    );
  });
  const persistencePending$ = state(false);
  const finishHandoff$ = command(
    async (
      { get, set },
      restored: RestoredDraftState | null,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      set(persistencePending$, true);
      const [finished] = await Promise.allSettled([
        get(draft.composerDraftHandoff$)
          ? set(draft.finishComposerDraftHandoff$, restored, signal)
          : set(draft.reconcileComposerDraft$, signal),
      ]);
      signal.throwIfAborted();
      // Preserve confirmed removals and marks even if rebuilding a copy fails.
      // The serializer rejects unresolved originals rather than saving a subset.
      const [saved] = await Promise.allSettled([set(save$, signal)]);
      signal.throwIfAborted();
      if (saved?.status === "fulfilled") {
        set(persistencePending$, false);
      }
      if (finished?.status === "rejected") {
        throw finished.reason;
      }
      if (saved?.status === "rejected") {
        throw saved.reason;
      }
    },
  );
  const load$ = command(
    async (
      { get, set },
      initial: ChatThreadDraft | undefined,
      signal: AbortSignal,
    ) => {
      const handoff = get(draft.composerDraftHandoff$);
      if (!handoff && get(persistencePending$)) {
        await set(finishHandoff$, null, signal);
        return;
      }
      if (get(hasLocalDraft$) && !handoff) {
        return;
      }
      if (handoff && !handoff.needsRemoteMerge) {
        await set(finishHandoff$, null, signal);
        return;
      }
      const threadDraft = initial ?? (await set(readInitial$, signal));
      signal.throwIfAborted();

      if (get(draft.composerDraftHandoff$)) {
        await set(
          finishHandoff$,
          threadDraft ? userMessageDraftState(threadDraft) : null,
          signal,
        );
        return;
      }

      if (!threadDraft || get(hasLocalDraft$)) {
        return;
      }

      const restoredDraft = userMessageDraftState(threadDraft);
      if (restoredDraft) {
        const restoredAttachments = restoredDraft.attachments.map(
          createRestoredAttachment,
        );
        const removedUnavailableAttachments = await set(
          draft.seed$,
          {
            suggestionDirection: threadDraft.suggestionPreset
              ? { ...threadDraft.suggestionPreset, direction_type: "preset" }
              : undefined,
            content: restoredDraft.content,
            userMessage: restoredDraft.userMessage,
            attachments: restoredAttachments,
          },
          signal,
        );
        if (removedUnavailableAttachments) {
          await set(save$, signal);
        }
      }
    },
  );
  return load$;
}
