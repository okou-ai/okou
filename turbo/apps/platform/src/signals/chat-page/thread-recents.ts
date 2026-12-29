import { command, computed, state } from "ccstate";
import {
  bindWorkspaceResize,
  createResizeMask,
} from "../okou-page/unified-chat-workspace.ts";
import { CHAT_THREAD_VIRTUAL_ROW_HEIGHT } from "../okou-page/sidebar-state.ts";
import { chatThreadIndicators$ } from "./chat-thread-indicators.ts";
import { chatListBindings$ } from "./chat-list-bindings.ts";
import { onRef, resetSignal } from "../utils.ts";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";

const DEFAULT_ROWS = 3;
const MAX_ROWS = 6;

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

const preferredRows$ = state(DEFAULT_ROWS);
const expanded$ = state(true);
const dragRows$ = state<number | null>(null);
const drag$ = resetSignal();
const availableRows$ = state(MAX_ROWS);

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
  return Math.min(MAX_ROWS, get(availableRows$));
});
export const recentsCount$ = computed((get) => {
  const count = get(dragRows$) ?? (get(expanded$) ? get(preferredRows$) : 0);
  return Math.min(count, get(recentsLimit$));
});
export const expandRecents$ = command(({ set }, open: boolean) => {
  set(expanded$, open);
});
export const resetRecents$ = command(({ set }) => {
  set(preferredRows$, DEFAULT_ROWS);
  set(expanded$, true);
});
export const resizeRecents$ = command(
  (
    { get, set },
    handle: HTMLDivElement,
    {
      pointerId,
      startY,
      initial,
      limit,
    }: {
      pointerId: number;
      startY: number;
      initial: number;
      limit: number;
    },
    owner: AbortSignal,
  ) => {
    const signal = set(drag$, owner);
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
        finish() {
          const rows = get(recentsCount$);
          if (rows !== initial) {
            set(expanded$, rows > 0);
            if (rows > 0) {
              set(preferredRows$, rows);
            }
          }
          set(drag$);
        },
        onAbort() {
          set(dragRows$, null);
        },
      },
      signal,
    );
  },
);
