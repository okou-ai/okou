import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { pinChatThread$, unpinChatThread$ } from "../chat-page/chat-event.ts";
import { chatThreadsById$ } from "../chat-page/chat-thread-event-sourcing.ts";
import { setChatThreadArchivedWithFeedback$ } from "../chat-page/chat-thread-archive.ts";
import { openRenameChatThreadDialogForThreadId$ } from "../chat-page/chat-thread-rename.ts";
import {
  withModelReasoningEffort,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type { ComposerSignals } from "./composer-signals.ts";
import type { HomeCapability } from "./composer-home.ts";
import { leaveSlash$ } from "./composer-business-actions.ts";
import { commitExplicitModelSelection$ } from "./model-default-selection.ts";
import { command } from "ccstate";
import {
  currentLeftThread$,
  currentRightThread$,
} from "../chat-page/chat-thread-panes.ts";

/**
 * Starts choosing messages to share in the open thread the composer belongs
 * to. The sharing flow lives on the thread's panel, which the composer does
 * not hold, so this finds it among the open panes.
 */
const startComposerThreadSharing$ = command(
  ({ get, set }, threadId: string, signal: AbortSignal) => {
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (candidate) => {
        return candidate?.threadId === threadId;
      },
    );
    return thread ? set(thread.sharing.start$, signal) : undefined;
  },
);

export type SlashThreadAction =
  "new-chat" | "rename" | "pin" | "archive" | "share";

export const runThreadActionFromSlash$ = command(
  (
    { get, set },
    composer: ComposerSignals,
    action: SlashThreadAction,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { threadId } = composer;
    if (threadId === undefined) {
      return;
    }
    set(leaveSlash$, composer);
    switch (action) {
      case "new-chat": {
        return set(detachedNavigateTo$, ROUTES.home);
      }
      case "rename": {
        return set(openRenameChatThreadDialogForThreadId$, threadId, signal);
      }
      case "pin": {
        const thread = get(chatThreadsById$).get(threadId);
        const pinned = thread ? get(thread.pinned$) : false;
        return set(
          pinned ? unpinChatThread$ : pinChatThread$,
          threadId,
          signal,
        );
      }
      case "archive": {
        return set(
          setChatThreadArchivedWithFeedback$,
          { threadId, archived: true },
          signal,
        );
      }
      case "share": {
        return set(startComposerThreadSharing$, threadId, signal);
      }
    }
  },
);

export const openModelPickerFromSlash$ = command(
  ({ set }, composer: ComposerSignals) => {
    set(leaveSlash$, composer);
    set(composer.model.setModelPickerOpen$, true);
  },
);

export const selectFromSlashModelMenu$ = command(
  async (
    { get, set },
    composer: ComposerSignals,
    choice: { model: string | null } | { effort: ReasoningEffort },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if ("model" in choice) {
      set(leaveSlash$, composer);
      return set(
        commitExplicitModelSelection$,
        composer.model,
        choice.model,
        signal,
      );
    }
    const current = get(composer.model.modelSelection$);
    const selection = await current;
    signal.throwIfAborted();
    if (
      !selection?.selectedModel ||
      get(composer.model.modelSelection$) !== current
    ) {
      return;
    }
    set(leaveSlash$, composer);
    return set(
      composer.model.setModelSelection$,
      {
        ...selection,
        modelSettings: withModelReasoningEffort(selection.modelSettings, {
          model: selection.selectedModel,
          effort: choice.effort,
        }),
      },
      signal,
    );
  },
);

export const activateComposerCapability$ = command(
  (
    { set },
    composer: ComposerSignals,
    origin: "slash" | "tray",
    capability: HomeCapability,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (origin === "slash") {
      set(leaveSlash$, composer);
    }
    return set(composer.taskChips.home.activateCapability$, capability, signal);
  },
);
