import type { Editor, EditorEvents } from "@tiptap/core";
import { command, computed, type Command } from "ccstate";
import {
  onDomEventFn,
  onRef,
  resetSignal,
  waitForBrowserPaint,
} from "../utils.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";

import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";

// The new sheet leaves 18px for its border and margins outside the panes.
export const threadPanelSplitQuery$ = computed((get) => {
  return get(desktopWorkspaceMode$)
    ? "(min-width: 838px)"
    : "(min-width: 80rem)";
});
const resetHiddenLayoutRestore$ = resetSignal();

/** Preserve before publication, while the narrow transcript still has geometry. */
export const prepareNarrowPanelScroll$ = command(({ get, set }) => {
  set(resetHiddenLayoutRestore$);
  if (window.matchMedia(get(threadPanelSplitQuery$)).matches) {
    return;
  }
  for (const thread of new Set([
    get(currentLeftThread$),
    get(currentRightThread$),
  ])) {
    if (thread) {
      set(thread.preserveHiddenLayout$);
    }
  }
});

/** The closing command owns the reveal; a reopen cancels only this await. */
export const restoreNarrowPanelScroll$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const restoreSignal = set(resetHiddenLayoutRestore$, signal);
    const threads = new Set([
      get(currentLeftThread$),
      get(currentRightThread$),
    ]);
    if (
      !Array.from(threads).some((thread) => {
        return thread !== null && set(thread.hasPreservedHiddenLayout$);
      })
    ) {
      return;
    }
    // The page owns the frame. A reopen only invalidates the restoration.
    await waitForBrowserPaint(signal);
    signal.throwIfAborted();
    if (restoreSignal.aborted) {
      return;
    }
    const currentThreads = new Set([
      get(currentLeftThread$),
      get(currentRightThread$),
    ]);
    const restorations = await Promise.allSettled(
      Array.from(threads, async (thread) => {
        if (thread && currentThreads.has(thread)) {
          await set(thread.restoreHiddenLayout$, restoreSignal);
        }
      }),
    );
    signal.throwIfAborted();
    for (const restoration of restorations) {
      // Reopen supersedes only layout work, not the navigation that adopted it.
      if (
        restoration.status === "rejected" &&
        (!restoreSignal.aborted || restoration.reason !== restoreSignal.reason)
      ) {
        throw restoration.reason;
      }
    }
  },
);

/** Reflow keeps measured reading anchors and completes hidden initial requests. */
export const restoreChatLayoutScroll$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const threads = new Set([
      get(currentLeftThread$),
      get(currentRightThread$),
    ]);
    await Promise.all(
      Array.from(threads, async (thread) => {
        if (thread) {
          await set(thread.restoreScrollPositionForLayout$, signal);
        }
      }),
    );
  },
);

/** Transactions acknowledge the editor DOM even when draft sync suppresses onUpdate. */
export function createChatComposerLayoutOnRef(
  editor: Editor,
  restoreScrollPosition$: Command<Promise<void>, [AbortSignal]>,
) {
  return onRef(
    command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
      const restore = onDomEventFn(
        async ({
          transaction,
          appendedTransactions,
        }: EditorEvents["transaction"]) => {
          if (
            transaction.docChanged ||
            appendedTransactions.some((appended) => {
              return appended.docChanged;
            })
          ) {
            await set(restoreScrollPosition$, signal);
          }
        },
      );
      editor.on("transaction", restore);
      signal.addEventListener(
        "abort",
        () => {
          editor.off("transaction", restore);
        },
        { once: true },
      );
    }),
  );
}
