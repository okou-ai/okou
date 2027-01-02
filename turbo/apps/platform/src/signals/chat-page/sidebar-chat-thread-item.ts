import { expandWorkspacePanel$ } from "./panel-coordinator.ts";
import { panelCollapsed$, sideChatId$ } from "./panel-location.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { pathParams$ } from "../route.ts";
import { setPendingDeleteThreadId$ } from "../okou-page/sidebar-state.ts";
import { chatThreadsById$ } from "./chat-thread-event-sourcing.ts";
import { sidebarActiveThreadIds$ } from "./chat-thread-indicators.ts";
import { pinChatThread$, unpinChatThread$ } from "./chat-event.ts";
import { currentLeftThread$, unloadRightThread$ } from "./chat-thread-panes.ts";
import {
  canOpenSideChat$,
  loadLeftThread$,
  loadRightThread$,
} from "./chat-thread-pane-navigation.ts";
import {
  openRenameChatThreadDialogForThreadId$,
  renameChatThreadFromInput$,
} from "./chat-thread-rename.ts";
import { markChatThreadUnread$ } from "./chat-thread-mark-unread.ts";
import { setChatThreadArchivedWithFeedback$ } from "./chat-thread-archive.ts";
import { setChatThreadMutedWithFeedback$ } from "./chat-thread-mute.ts";
import { sidebarUnreadThreadIds$ } from "./sidebar-unread-threads.ts";
import { detach, onRef, Reason } from "../utils.ts";

export type SidebarChatThreadIndicatorState =
  "running" | "muted" | "unread" | "draft";

type SidebarChatThreadPaneIndicator = "main" | "panel";
type SidebarChatThreadTargetPane = "main" | "panel";

export interface SidebarChatThreadItemSignals {
  readonly threadId: string;
  readonly title$: Computed<string | null>;
  readonly archived$: Computed<boolean>;
  readonly muted$: Computed<boolean>;
  readonly pinned$: Computed<boolean>;
  readonly currentPage$: Computed<boolean>;
  readonly highlighted$: Computed<boolean>;
  readonly unread$: Computed<Promise<boolean>>;
  readonly paneIndicator$: Computed<SidebarChatThreadPaneIndicator | null>;
  readonly indicatorState$: Computed<
    Promise<SidebarChatThreadIndicatorState | null>
  >;
  readonly select$: Command<boolean, [SidebarChatThreadTargetPane]>;
  readonly togglePinned$: Command<Promise<void>, [AbortSignal]>;
  readonly toggleArchived$: Command<Promise<void>, [AbortSignal]>;
  readonly toggleMuted$: Command<Promise<void>, [AbortSignal]>;
  readonly markUnread$: Command<Promise<void>, [AbortSignal]>;
  readonly openRename$: Command<void, [AbortSignal]>;
  readonly inlineRenaming$: Computed<boolean>;
  readonly startInlineRename$: Command<void, []>;
  readonly commitInlineRename$: Command<Promise<void>, [string, AbortSignal]>;
  readonly cancelInlineRename$: Command<void, []>;
  readonly inlineRenameInputRef$: Command<
    (() => void) | undefined,
    [HTMLInputElement | null]
  >;
  readonly requestDelete$: Command<void, []>;
}

// One sidebar title is edited in place at a time: the blur that leaves one
// field commits it before a double-click can open the next.
const inlineRenameOwner$ = state<symbol | null>(null);

type InlineRenameSignals = Pick<
  SidebarChatThreadItemSignals,
  | "inlineRenaming$"
  | "startInlineRename$"
  | "commitInlineRename$"
  | "cancelInlineRename$"
  | "inlineRenameInputRef$"
>;

function createInlineRenameSignals(
  threadId: string,
  rootSignal: AbortSignal,
): InlineRenameSignals {
  // The same chat can appear in both the main list and Recents. Only the
  // instance that received the double-click owns the inline editor.
  const owner = Symbol(threadId);
  const commitInlineRename$ = command(
    async ({ get, set }, value: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      // Escape ends the edit before focus leaves the field, and a committed
      // field still unmounts afterwards; only the first of these owns it.
      if (get(inlineRenameOwner$) !== owner) {
        return;
      }
      set(inlineRenameOwner$, null);
      await set(renameChatThreadFromInput$, { threadId, input: value }, signal);
    },
  );

  return {
    inlineRenaming$: computed((get): boolean => {
      return get(inlineRenameOwner$) === owner;
    }),
    startInlineRename$: command(({ set }) => {
      set(inlineRenameOwner$, owner);
    }),
    commitInlineRename$,
    cancelInlineRename$: command(({ set }) => {
      set(inlineRenameOwner$, null);
    }),
    // Opens with the title selected, so typing replaces it and the arrow keys
    // keep it.
    inlineRenameInputRef$: onRef(
      command(({ set }, input: HTMLInputElement, signal: AbortSignal) => {
        input.focus();
        input.select();
        signal.addEventListener(
          "abort",
          () => {
            // A field that leaves the DOM, as when the virtual list scrolls
            // its row away or the chat list is hidden, never receives the
            // blur that commits it. React also replays a callback ref under
            // StrictMode, but that keeps the node in place.
            queueMicrotask(() => {
              if (!input.isConnected && !rootSignal.aborted) {
                detach(
                  set(commitInlineRename$, input.value, rootSignal),
                  Reason.DomCallback,
                );
              }
            });
          },
          { once: true },
        );
      }),
    ),
  };
}

interface SidebarChatThreadItemSignalsRegistry {
  reconcile(
    threadIds: readonly string[],
  ): readonly SidebarChatThreadItemSignals[];
}

function createThreadSelectionCommand(threadId: string) {
  return command(({ get, set }, pane: SidebarChatThreadTargetPane) => {
    if (pane === "panel") {
      if (!get(canOpenSideChat$)) {
        return false;
      }
      const currentLeftId = get(currentLeftThread$)?.threadId ?? null;
      const currentRightId = get(sideChatId$);
      if (threadId === currentLeftId) {
        return true;
      }
      if (threadId === currentRightId) {
        if (get(panelCollapsed$)) {
          set(expandWorkspacePanel$);
        } else {
          set(unloadRightThread$);
        }
      } else {
        set(loadRightThread$, threadId);
      }
    } else if (typeof get(pathParams$)?.threadId !== "string") {
      return false;
    } else if (get(currentLeftThread$)?.threadId !== threadId) {
      set(loadLeftThread$, threadId);
    }

    return true;
  });
}

function createSidebarChatThreadItemSignals(
  threadId: string,
  rootSignal: AbortSignal,
): SidebarChatThreadItemSignals {
  const thread$ = computed((get) => {
    return get(chatThreadsById$).get(threadId) ?? null;
  });
  const title$ = computed((get): string | null => {
    const thread = get(thread$);
    return thread ? get(thread.title$) : null;
  });
  const archived$ = computed((get): boolean => {
    const thread = get(thread$);
    return thread ? get(thread.meta$).archived : false;
  });
  const muted$ = computed((get): boolean => {
    const thread = get(thread$);
    return thread ? get(thread.muted$) : false;
  });
  const pinned$ = computed((get): boolean => {
    const thread = get(thread$);
    return thread ? get(thread.pinned$) : false;
  });
  const hasDraft$ = computed((get): boolean => {
    const thread = get(thread$);
    return thread ? get(thread.meta$).hasDraft === true : false;
  });
  const currentPage$ = computed((get): boolean => {
    return get(pathParams$)?.threadId === threadId;
  });
  const panelThreadId$ = computed((get): string | null => {
    const mainThreadId = get(pathParams$)?.threadId;
    const panelThreadId = get(panelCollapsed$) ? null : get(sideChatId$);
    return panelThreadId && panelThreadId !== mainThreadId
      ? panelThreadId
      : null;
  });
  const highlighted$ = computed((get): boolean => {
    return get(currentPage$) || get(panelThreadId$) === threadId;
  });
  const unread$ = computed(async (get): Promise<boolean> => {
    return (
      (await get(sidebarUnreadThreadIds$)).has(threadId) && !get(highlighted$)
    );
  });

  return {
    threadId,
    title$,
    archived$,
    muted$,
    pinned$,
    currentPage$,
    highlighted$,
    unread$,
    paneIndicator$: computed((get): SidebarChatThreadPaneIndicator | null => {
      const panelThreadId = get(panelThreadId$);
      if (!panelThreadId) {
        return null;
      }
      if (get(currentPage$)) {
        return "main";
      }
      return panelThreadId === threadId ? "panel" : null;
    }),
    indicatorState$: computed(
      async (get): Promise<SidebarChatThreadIndicatorState | null> => {
        if ((await get(sidebarActiveThreadIds$)).has(threadId)) {
          return "running";
        }
        if (get(muted$)) {
          return "muted";
        }
        if (await get(unread$)) {
          return "unread";
        }
        return get(hasDraft$) && !get(highlighted$) ? "draft" : null;
      },
    ),
    select$: createThreadSelectionCommand(threadId),
    togglePinned$: command(async ({ get, set }, signal: AbortSignal) => {
      if (!get(pinned$)) {
        await set(pinChatThread$, threadId, signal);
        return;
      }
      await set(unpinChatThread$, threadId, signal);
    }),
    toggleArchived$: command(async ({ get, set }, signal: AbortSignal) => {
      await set(
        setChatThreadArchivedWithFeedback$,
        { threadId, archived: !get(archived$) },
        signal,
      );
    }),
    toggleMuted$: command(async ({ get, set }, signal: AbortSignal) => {
      await set(
        setChatThreadMutedWithFeedback$,
        { threadId, muted: !get(muted$) },
        signal,
      );
    }),
    markUnread$: command(async ({ set }, signal: AbortSignal) => {
      await set(markChatThreadUnread$, { threadId }, signal);
    }),
    openRename$: command(({ set }, signal: AbortSignal) => {
      set(openRenameChatThreadDialogForThreadId$, threadId, signal);
    }),
    ...createInlineRenameSignals(threadId, rootSignal),
    requestDelete$: command(({ set }) => {
      set(setPendingDeleteThreadId$, threadId);
    }),
  };
}

export function createSidebarChatThreadItemSignalsRegistry(
  rootSignal: AbortSignal,
): SidebarChatThreadItemSignalsRegistry {
  let signalsByThreadId = new Map<string, SidebarChatThreadItemSignals>();

  return {
    reconcile(threadIds) {
      const nextSignalsByThreadId = new Map<
        string,
        SidebarChatThreadItemSignals
      >();
      const items = threadIds.map((threadId) => {
        const signals =
          signalsByThreadId.get(threadId) ??
          createSidebarChatThreadItemSignals(threadId, rootSignal);
        nextSignalsByThreadId.set(threadId, signals);
        return signals;
      });
      signalsByThreadId = nextSignalsByThreadId;
      return items;
    },
  };
}
