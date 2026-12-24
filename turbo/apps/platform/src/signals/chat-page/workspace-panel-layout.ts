import { command, computed, state } from "ccstate";
import { refreshWorkspaceLayout$ } from "./workspace-layout.ts";

import { localStorageSignals } from "../external/local-storage.ts";
import {
  CHAT_LIST_RESTORE_DISTANCE,
  CHAT_LIST_MIN_WIDTH,
  chatListWidth$,
  commitChatListWidth$,
  createResizeMask,
  bindWorkspaceResize,
  setLiveChatListWidth$,
  setStoredChatListHidden$,
} from "../okou-page/unified-chat-workspace.ts";
import { pageSignal$ } from "../page-signal.ts";
import {
  detach,
  onDomEventFn,
  onRef,
  Reason,
  resetSignal,
  waitForBrowserPaint,
} from "../utils.ts";

// Smallest the sidebar may shrink to before its content stops being usable.
export const CHAT_THREAD_PANEL_MIN_WIDTH = 400;
// Width the chat thread keeps so its composer never collapses. The side panel
// gets the rest: a 1440px browser screen is scaled to the panel, so its width
// is what keeps pages legible.
export const CHAT_THREAD_PANEL_MIN_THREAD_WIDTH = 420;
// All workspace panels share the same divider position.
export const CHAT_THREAD_PANEL_DEFAULT_SHARE = 0.55;
// The frame margin the sheet gains when the chat list folds away.
const WORKSPACE_FRAME_GAP = 8;
const KEYBOARD_STEP = 16;
const KEYBOARD_LARGE_STEP = 64;

const sidebarWidthStorage = localStorageSignals("workspace-panel-width");
const internalLiveSidebarWidth$ = state<number | null>(null);

export const workspacePanelWidth$ = computed((get) => {
  const live = get(internalLiveSidebarWidth$);
  if (live !== null) {
    return live;
  }
  const stored = Number(get(sidebarWidthStorage.get$));
  return Number.isFinite(stored) && stored >= CHAT_THREAD_PANEL_MIN_WIDTH
    ? stored
    : null;
});

const writeSidebarWidth$ = command(({ set }, width: number | null) => {
  if (width === null) {
    set(sidebarWidthStorage.clear$);
  } else {
    set(sidebarWidthStorage.set$, String(Math.round(width)));
  }
  set(internalLiveSidebarWidth$, null);
});

interface SidebarDragGeometry {
  readonly containerRight: number;
  readonly containerWidth: number;
  readonly listWidth: number;
}

interface SidebarDragResult {
  readonly width: number;
  readonly listWidth: number;
  readonly listHidden: boolean;
  readonly atMin: boolean;
  readonly atMax: boolean;
}

/**
 * Widening the panel past the thread's minimum takes the room from the chat
 * list, then folds the list away. Every step is computed from the gesture's
 * starting geometry, so dragging back within one gesture restores the list.
 */
function sidebarDragLayout(
  geometry: SidebarDragGeometry,
  pointerX: number,
  listFolded: boolean,
): SidebarDragResult {
  const desired = geometry.containerRight - pointerX;
  const maxWithList =
    geometry.containerWidth - CHAT_THREAD_PANEL_MIN_THREAD_WIDTH;
  const foldedMax =
    geometry.listWidth === 0
      ? maxWithList
      : maxWithList + geometry.listWidth - WORKSPACE_FRAME_GAP;
  const result = (
    width: number,
    listWidth: number,
    listHidden: boolean,
  ): SidebarDragResult => {
    return {
      width,
      listWidth,
      listHidden,
      atMin: width <= CHAT_THREAD_PANEL_MIN_WIDTH,
      atMax: width >= foldedMax,
    };
  };
  const foldWidth = maxWithList + geometry.listWidth - CHAT_LIST_MIN_WIDTH;
  const foldThreshold =
    foldWidth - (listFolded ? CHAT_LIST_RESTORE_DISTANCE : 0);
  if (geometry.listWidth > 0 && desired > foldThreshold) {
    return result(
      Math.max(CHAT_THREAD_PANEL_MIN_WIDTH, Math.min(desired, foldedMax)),
      geometry.listWidth,
      true,
    );
  }
  if (desired <= maxWithList || geometry.listWidth === 0) {
    return result(
      Math.max(
        CHAT_THREAD_PANEL_MIN_WIDTH,
        Math.min(desired, Math.max(CHAT_THREAD_PANEL_MIN_WIDTH, maxWithList)),
      ),
      geometry.listWidth,
      geometry.listWidth === 0,
    );
  }
  return result(desired, geometry.listWidth - (desired - maxWithList), false);
}

const internalWorkspacePanelResizing$ = state(false);
export const workspacePanelResizing$ = computed((get) => {
  return get(internalWorkspacePanelResizing$);
});

const resetWorkspacePanelResize$ = resetSignal();

const finishWorkspacePanelResize$ = command(
  async ({ get, set }, signal: AbortSignal, ownerSignal: AbortSignal) => {
    // Persist the terminal sample before page cancellation can interrupt paint.
    const live = get(internalLiveSidebarWidth$);
    if (live !== null) {
      set(writeSidebarWidth$, live);
    }
    set(commitChatListWidth$);
    // Paint the final coordinate while this gesture still owns transitions.
    await waitForBrowserPaint(signal);
    signal.throwIfAborted();
    // Capture and the mask are already released; now relinquish transitions.
    set(resetWorkspacePanelResize$);
    await set(refreshWorkspaceLayout$, ownerSignal);
  },
);

const changeSidebarWidth$ = command(
  async ({ set }, width: number | null, signal: AbortSignal) => {
    set(writeSidebarWidth$, width);
    await set(refreshWorkspaceLayout$, signal);
  },
);

const workspacePanelDragMaskEl$ = computed(() => {
  return createResizeMask("data-chat-thread-sidebar-resize-mask");
});

const startWorkspacePanelResize$ = command(
  (
    { get, set },
    container: HTMLElement,
    handle: HTMLDivElement,
    {
      pointerId,
      startX,
    }: { readonly pointerId: number; readonly startX: number },
    ownerSignal: AbortSignal,
  ): void => {
    ownerSignal.throwIfAborted();

    const rect = container.getBoundingClientRect();
    const geometry: SidebarDragGeometry = {
      containerRight: rect.right,
      containerWidth: rect.width,
      // Only a visible left pane can surrender space to this gesture.
      // A right-only page must never change the saved chat layout.
      listWidth: container.closest('[data-chat-list="expanded"]')
        ? get(chatListWidth$)
        : 0,
    };
    let listFolded = geometry.listWidth === 0;
    const handleRect = handle.getBoundingClientRect();
    // Keep the distance from the seam's centre instead of snapping a wide hit
    // target to the pointer. Non-rendered synthetic handles have no geometry.
    const grabOffset =
      handleRect.width > 0
        ? startX - (handleRect.left + handleRect.width / 2)
        : 0;
    const dragSignal = set(resetWorkspacePanelResize$, ownerSignal);
    // Capture before mounting the mask so a failed capture cannot leave it
    // blocking the page. Events stay on this owner across embedded frames.
    handle.setPointerCapture(pointerId);
    const dragMaskEl = get(workspacePanelDragMaskEl$);

    const moveResize = bindWorkspaceResize(
      {
        handle,
        pointerId,
        mask: dragMaskEl,
        onMove: (pointerX) => {
          const next = sidebarDragLayout(
            geometry,
            pointerX - grabOffset,
            listFolded,
          );
          listFolded = next.listHidden;
          // At a limit the cursor points the only way the divider can still go.
          dragMaskEl.style.cursor = next.atMax
            ? "e-resize"
            : next.atMin
              ? "w-resize"
              : "col-resize";
          if (geometry.listWidth > 0) {
            set(setStoredChatListHidden$, next.listHidden, dragSignal);
            set(
              setLiveChatListWidth$,
              next.listWidth === geometry.listWidth ? null : next.listWidth,
              dragSignal,
            );
          }
          const width = Math.round(next.width);
          if (get(internalLiveSidebarWidth$) !== width) {
            set(internalLiveSidebarWidth$, width);
            detach(
              set(refreshWorkspaceLayout$, dragSignal),
              Reason.DomCallback,
              "live utility sidebar width layout",
            );
          }
        },
        finish: () => {
          return set(finishWorkspacePanelResize$, dragSignal, ownerSignal);
        },
        onAbort: () => {
          dragMaskEl.style.cursor = "col-resize";
          set(internalWorkspacePanelResizing$, false);
        },
      },
      dragSignal,
    );
    set(internalWorkspacePanelResizing$, true);
    // Freeze a measurable seam before cancelling an in-flight width animation.
    if (handleRect.width > 0) {
      moveResize(startX);
    }
  },
);

export const workspacePanelResizeHandleRef$ = onRef(
  command(({ get, set }, handle: HTMLDivElement, mountSignal: AbortSignal) => {
    handle.addEventListener(
      "pointerdown",
      (event) => {
        if (!event.isPrimary || event.button !== 0) {
          return;
        }
        const container = handle.parentElement;
        if (!container) {
          return;
        }
        const ownerSignal = AbortSignal.any([mountSignal, get(pageSignal$)]);
        if (ownerSignal.aborted) {
          return;
        }
        // Resizing owns this gesture; do not start native text selection.
        event.preventDefault();
        set(
          startWorkspacePanelResize$,
          container,
          handle,
          { pointerId: event.pointerId, startX: event.clientX },
          ownerSignal,
        );
      },
      { signal: mountSignal },
    );
    handle.addEventListener(
      "dblclick",
      onDomEventFn(() => {
        return set(
          changeSidebarWidth$,
          null,
          AbortSignal.any([mountSignal, get(pageSignal$)]),
        );
      }),
      { signal: mountSignal },
    );
    handle.addEventListener(
      "keydown",
      onDomEventFn<KeyboardEvent>((event) => {
        const container = handle.parentElement;
        if (!container) {
          return;
        }
        const signal = AbortSignal.any([mountSignal, get(pageSignal$)]);
        const containerWidth = container.getBoundingClientRect().width;
        const maxWidth = Math.max(
          CHAT_THREAD_PANEL_MIN_WIDTH,
          containerWidth - CHAT_THREAD_PANEL_MIN_THREAD_WIDTH,
        );
        const width = Math.min(
          get(workspacePanelWidth$) ??
            Math.max(
              CHAT_THREAD_PANEL_MIN_WIDTH,
              containerWidth * CHAT_THREAD_PANEL_DEFAULT_SHARE,
            ),
          maxWidth,
        );
        const step = event.shiftKey ? KEYBOARD_LARGE_STEP : KEYBOARD_STEP;
        // The panel sits right of the divider: moving it left widens it.
        const next =
          event.key === "ArrowLeft"
            ? width + step
            : event.key === "ArrowRight"
              ? width - step
              : event.key === "Home"
                ? CHAT_THREAD_PANEL_MIN_WIDTH
                : event.key === "End"
                  ? maxWidth
                  : null;
        if (event.key === "Enter") {
          // The focused separator owns Enter as "restore the default width".
          event.preventDefault();
          return set(changeSidebarWidth$, null, signal);
        }
        if (next === null) {
          return;
        }
        // Arrow, Home and End keys resize instead of scrolling the page.
        event.preventDefault();
        return set(
          changeSidebarWidth$,
          Math.min(Math.max(next, CHAT_THREAD_PANEL_MIN_WIDTH), maxWidth),
          signal,
        );
      }),
      { signal: mountSignal },
    );
  }),
);
