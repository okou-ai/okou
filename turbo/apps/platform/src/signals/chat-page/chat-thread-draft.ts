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
      get(draft.quotedMedia$).length > 0 ||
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
      // Reconciliation removes confirmed missing files before serialization.
      // Leave the merge or save outstanding on failure so a remount retries
      // the local document, without prepending the remote draft again.
      if (get(draft.composerDraftHandoff$)) {
        await set(draft.finishComposerDraftHandoff$, restored, signal);
      } else {
        await set(draft.reconcileComposerDraft$, signal);
      }
      signal.throwIfAborted();
      await set(save$, signal);
      signal.throwIfAborted();
      set(persistencePending$, false);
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
