import { command } from "ccstate";
import { pendingChatThreadActions$ } from "./chat-thread-submission.ts";
import { i18n } from "../../i18n/index.ts";
import { navigateToNewChat$ } from "../okou-page/nav.ts";
import { ensureDraft$ } from "../okou-page/workspace-draft.ts";
import { pageSignal$ } from "../page-signal.ts";
import { rootSignal$ } from "../root-signal.ts";
import { ROUTES } from "../route-paths.ts";
import { waitLoopUntil } from "../utils.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { eventDrivenChatThreads$ } from "./chat-thread-event-sourcing.ts";

// The destination page sets up, mounts its composer and merges the saved
// draft after navigation. About two seconds of frame-length polls covers all
// three; past that the highlight is skipped.
const LANDING_POLL_MS = 16;
const LANDING_POLL_LIMIT = 120;

interface LandingWatch {
  readonly threadId: string;
  /** The page Fork was chosen on; navigation replaces it. */
  readonly sourcePage: AbortSignal;
  readonly currentPage: () => AbortSignal;
  readonly isMergingDraft: () => boolean;
}

/**
 * Point at the reference the member asked for once the destination composer
 * renders it, whether Fork placed it now or the draft already held it. Wait
 * for the destination page and its saved-draft merge first: both re-render
 * the editor and would drop a mark placed earlier. The chip's node view
 * clears the mark when its highlight ends.
 */
async function markLandedReference(
  watch: LandingWatch,
  signal: AbortSignal,
): Promise<void> {
  let polls = 0;
  await waitLoopUntil(
    () => {
      polls += 1;
      const page = watch.currentPage();
      if (page !== watch.sourcePage) {
        if (page.aborted) {
          return true;
        }
        if (!watch.isMergingDraft()) {
          const reference = document.querySelector<HTMLElement>(
            `[role="textbox"] [data-chat-thread-mention="${watch.threadId}"]`,
          );
          if (reference) {
            reference.dataset.landed = "";
            return true;
          }
        }
      }
      return polls >= LANDING_POLL_LIMIT;
    },
    LANDING_POLL_MS,
    signal,
  );
}

export const forkChatThread$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
    const { draft } = await set(ensureDraft$, signal);
    const thread = get(eventDrivenChatThreads$).find((item) => {
      return item.id === threadId;
    });
    if (!thread || get(pendingChatThreadActions$).has(threadId)) {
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
      signal,
    );
    if (thread.projectId) {
      set(detachedNavigateTo$, ROUTES.project, {
        pathParams: { projectId: thread.projectId },
      });
    } else {
      set(navigateToNewChat$, signal);
    }
    // Navigation aborts the page Fork ran on before the destination page
    // exists, so the bounded watch runs on the app's lifetime and stops when
    // the destination page is left.
    await Promise.all([
      prepared,
      markLandedReference(
        {
          threadId,
          sourcePage: signal,
          currentPage: () => {
            return get(pageSignal$);
          },
          isMergingDraft: () => {
            return get(draft.composerDraftHandoff$) !== null;
          },
        },
        get(rootSignal$),
      ),
    ]);
  },
);
