import { command, computed, state } from "ccstate";
import { array, object, string } from "zod";
import { currentWorkspaceIdentity$ } from "../auth.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import {
  bindWorkspaceResize,
  createResizeMask,
} from "../okou-page/unified-chat-workspace.ts";
import { CHAT_THREAD_VIRTUAL_ROW_HEIGHT } from "../okou-page/sidebar-state.ts";
import { threadRecentsEnabled$ } from "../external/feature-switch.ts";
import { chatListBindings$ } from "./chat-list-bindings.ts";
import { jsonParseOr, onRef, resetSignal } from "../utils.ts";
import { chatThreadMetaMap$ } from "./chat-thread-event-sourcing.ts";

const DEFAULT_ROWS = 3;
const MAX_ROWS = 6;
const visitsSchema = array(object({ id: string() }));

function visits(value: string | null) {
  const parsed = visitsSchema.safeParse(
    jsonParseOr<unknown>(value ?? "[]", null),
  );
  return parsed.success ? parsed.data : [];
}

const visitStorage$ = computed(async (get) => {
  const owner = await get(currentWorkspaceIdentity$);
  return owner
    ? localStorageSignals(`thread-recents:${owner.orgId}:${owner.userId}`)
    : null;
});

// A filter can navigate the main pane to its first match. Keep the same
// recent rows, including which explicit visit is omitted, during that jump.
const filterTarget$ = state<string | null>(null);
const lastOpened$ = state<string | null>(null);
export const preserveRecentsForFilter$ = command(({ get, set }, id: string) => {
  if (get(threadRecentsEnabled$)) {
    if (!get(currentChatThreadId$)) {
      set(lastOpened$, null);
    }
    set(filterTarget$, id);
  }
});

// Record successful primary visits only. Background activity and the side pane
// must never change this order. Keep one extra slot for the open chat.
export const recordThreadVisit$ = command(
  async ({ get, set }, id: string, signal: AbortSignal) => {
    const automatic = get(filterTarget$) === id;
    set(filterTarget$, null);
    if (automatic) {
      return;
    }
    const storage = await get(visitStorage$);
    signal.throwIfAborted();
    if (!storage) {
      return;
    }
    const previous = visits(set(storage.readFresh$)).filter((visit) => {
      return visit.id !== id;
    });
    set(lastOpened$, id);
    set(storage.set$, JSON.stringify([{ id }, ...previous.slice(0, MAX_ROWS)]));
  },
);

export const recentThreads$ = computed(async (get) => {
  const storage = await get(visitStorage$);
  const history = storage ? visits(get(storage.get$)) : [];
  const excluded = get(currentChatThreadId$) ? get(lastOpened$) : null;
  const threads = get(chatThreadMetaMap$);
  const ids = history
    .map((visit) => {
      return visit.id;
    })
    .filter((id) => {
      return id !== excluded && threads.has(id);
    })
    .slice(0, MAX_ROWS);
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

export const recentsResizing$ = computed((get) => {
  return get(dragRows$) !== null;
});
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
