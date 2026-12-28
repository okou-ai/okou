import { command, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { navigateToNewChat$ } from "../okou-page/nav.ts";
import { ensureDraft$ } from "../okou-page/workspace-draft.ts";
import { ROUTES } from "../route-paths.ts";
import { waitLoopUntil } from "../utils.ts";
import { workspaceChatComposerSignals$ } from "../okou-page/workspace-composer-signals.ts";
import type { DraftSignals } from "../okou-page/chat-draft.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { eventDrivenChatThreads$ } from "./chat-thread-event-sourcing.ts";

interface ForkLanding {
  readonly threadId: string;
  readonly projectId: string | null;
}

const pendingLanding$ = state<ForkLanding | null>(null);

// Claim the highlight before waiting for the saved draft. Leaving this page
// cancels the highlight, even if a later page displays the same reference.
export const takeForkLanding$ = command(
  ({ get, set }, projectId: string | null, signal: AbortSignal) => {
    signal.throwIfAborted();
    const landing = get(pendingLanding$);
    if (!landing) {
      return null;
    }
    set(pendingLanding$, null);
    return landing.projectId === projectId ? landing.threadId : null;
  },
);

// Wait for the destination editor and draft merge, independently of the
// subsequent server save. A side pane can display the same reference.
const LANDING_POLL_MS = 16;
const LANDING_POLL_LIMIT = 120;

export const markForkLanding$ = command(
  async (
    { get },
    threadId: string,
    draft: DraftSignals,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { editor } = get(workspaceChatComposerSignals$).editor;
    let polls = 0;
    await waitLoopUntil(
      () => {
        polls += 1;
        if (
          !editor.isDestroyed &&
          editor.view.dom.isConnected &&
          !get(draft.composerDraftHandoff$)
        ) {
          const reference = editor.view.dom.querySelector<HTMLElement>(
            `[data-chat-thread-mention="${threadId}"]`,
          );
          if (reference) {
            reference.dataset.landed = "";
          }
          // The member can remove the reference while the draft is loading.
          return true;
        }
        return polls >= LANDING_POLL_LIMIT;
      },
      LANDING_POLL_MS,
      signal,
    );
  },
);

export const forkChatThread$ = command(
  async (
    { get, set },
    threadId: string,
    pageSignal: AbortSignal,
    rootSignal: AbortSignal,
  ) => {
    const { draft } = await set(ensureDraft$, pageSignal);
    pageSignal.throwIfAborted();
    rootSignal.throwIfAborted();
    const thread = get(eventDrivenChatThreads$).find((item) => {
      return item.id === threadId;
    });
    if (!thread) {
      return;
    }
    const titleSnapshot =
      thread.title ||
      i18n.t(($) => {
        return $.chat.newChat;
      });
    // Prepending installs the reference synchronously. Navigate while the new
    // composer takes over loading and reconciling the workspace draft.
    const prepared = set(
      draft.prependComposerDraft$,
      {
        draftUserMessage: {
          version: 1,
          parts: [
            { type: "chat_thread", threadId, titleSnapshot },
            { type: "text", text: " " },
          ],
        },
        draftAttachments: null,
      },
      rootSignal,
    );
    set(pendingLanding$, { threadId, projectId: thread.projectId });
    if (thread.projectId) {
      set(detachedNavigateTo$, ROUTES.project, {
        pathParams: { projectId: thread.projectId },
      });
    } else {
      set(navigateToNewChat$, rootSignal);
    }
    await prepared;
  },
);
