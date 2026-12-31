import type { UserPreferences } from "@okouai/api-contracts/contracts/user-preferences";
import { RECENT_CHAT_THREAD_LIMIT } from "@okouai/api-contracts/validators/chat-threads";
import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  updateUserPreference$,
  userPreferences$,
} from "../okou-page/settings/user-preferences.ts";
import {
  bindWorkspaceResize,
  createResizeMask,
} from "../okou-page/unified-chat-workspace.ts";
import { CHAT_THREAD_VIRTUAL_ROW_HEIGHT } from "../okou-page/sidebar-state.ts";
import { chatThreadIndicators$ } from "./chat-thread-indicators.ts";
import { chatListBindings$ } from "./chat-list-bindings.ts";
import { onRef, resetSignal, throttleCommand } from "../utils.ts";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";

const DEFAULT_ROWS = 3;

export const recentThreads$ = computed(async (get) => {
  const { recentThreadIds } = await get(chatThreadIndicators$);
  const threads = get(chatThreadMetaMap$);
  const ids = (recentThreadIds ?? []).filter((id) => {
    return threads.has(id);
  });
  // Reconcile separately so a fold or filter in the main list cannot evict
  // a mounted recent row's menu and inline editing signals.
  return get(chatListBindings$).recentItems.reconcile(ids);
});

type RecentsLayout = Pick<
  UserPreferences,
  "threadRecentsCollapsed" | "threadRecentsExpandedRows"
>;

const chosenLayout$ = state<RecentsLayout | null>(null);
const dragRows$ = state<number | null>(null);
const drag$ = resetSignal();
const availableRows$ = state(RECENT_CHAT_THREAD_LIMIT);

export const recentsLayout$ = computed(
  (get): RecentsLayout | Promise<RecentsLayout> => {
    return get(chosenLayout$) ?? get(userPreferences$);
  },
);

// Serialize completed gestures. A quick sequence of clicks only needs the
// latest layout once the in-flight write finishes.
const saveLayout$ = throttleCommand(
  command(
    (
      { get, set },
      session: string,
      layout: RecentsLayout,
      signal: AbortSignal,
    ) => {
      if (session !== get(authenticatedSessionKey$)) {
        throw new DOMException("Authenticated session changed", "AbortError");
      }
      return set(updateUserPreference$, layout, signal);
    },
  ),
  0,
  (session) => {
    return session;
  },
);
export const changeRecentsLayout$ = command(
  ({ get, set }, open: boolean, expandedRows: number, signal: AbortSignal) => {
    const session = get(authenticatedSessionKey$);
    if (!session) {
      return;
    }
    const layout = {
      threadRecentsCollapsed: !open,
      threadRecentsExpandedRows: expandedRows,
    };
    set(chosenLayout$, layout);
    return set(saveLayout$, session, layout, signal).finally(() => {
      if (get(chosenLayout$) === layout) {
        set(chosenLayout$, null);
      }
    });
  },
);

// Reserve room for the column header, pinned actions, and main list on short
// windows. Never clip a link or leave it focusable outside the visible rows.
export const recentsPanelRef$ = onRef(
  command(({ set }, element: HTMLElement, signal: AbortSignal) => {
    function measure() {
      const height = element.parentElement?.clientHeight;
      if (height) {
        set(
          availableRows$,
          Math.max(
            1,
            Math.floor((height - 392) / CHAT_THREAD_VIRTUAL_ROW_HEIGHT),
          ),
        );
      }
    }
    measure();
    window.addEventListener("resize", measure, { signal });
  }),
);

export const recentsLimit$ = computed((get) => {
  return Math.min(RECENT_CHAT_THREAD_LIMIT, get(availableRows$));
});
export const recentsDragRows$ = computed((get) => {
  return get(dragRows$);
});
export const resetRecents$ = command(({ set }, signal: AbortSignal) => {
  return set(changeRecentsLayout$, true, DEFAULT_ROWS, signal);
});
export const resizeRecents$ = command(
  (
    { get, set },
    handle: HTMLDivElement,
    {
      pointerId,
      startY,
      initial,
      expandedRows,
      limit,
    }: {
      pointerId: number;
      startY: number;
      initial: number;
      expandedRows: number;
      limit: number;
    },
    pageSignal: AbortSignal,
    preferenceSignal: AbortSignal,
  ) => {
    const signal = set(drag$, pageSignal);
    const mask = createResizeMask("data-recents-resize-mask");
    mask.style.cursor = "row-resize";
    handle.setPointerCapture(pointerId);
    set(dragRows$, initial);
    bindWorkspaceResize(
      {
        handle,
        pointerId,
        mask,
        axis: "y",
        onMove(y) {
          const rows =
            initial + Math.round((startY - y) / CHAT_THREAD_VIRTUAL_ROW_HEIGHT);
          set(dragRows$, Math.max(0, Math.min(rows, limit)));
        },
        finish(): Promise<void> | void {
          const rows = get(dragRows$);
          set(drag$);
          if (rows !== null && rows !== initial) {
            return set(
              changeRecentsLayout$,
              rows > 0,
              rows === 0 ? expandedRows : rows,
              preferenceSignal,
            );
          }
        },
        onAbort() {
          set(dragRows$, null);
        },
      },
      signal,
    );
  },
);
