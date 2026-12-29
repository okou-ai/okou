import { command, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { navigateToNewChat$ } from "../okou-page/nav.ts";
import { ensureDraft$ } from "../okou-page/workspace-draft.ts";
import { ROUTES } from "../route-paths.ts";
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
