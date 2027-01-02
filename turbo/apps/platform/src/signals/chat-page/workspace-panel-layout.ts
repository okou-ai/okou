import { command, computed, state } from "ccstate";
import { refreshWorkspaceLayout$ } from "./workspace-layout.ts";

import { localStorageSignals } from "../external/local-storage.ts";
import {
  CHAT_LIST_RESTORE_DISTANCE,
  CHAT_LIST_MIN_WIDTH,
  readChatListWidth$,
  commitChatListLayout$,
  discardChatListLayout$,
  createResizeMask,
  createWorkspaceResizeHandle,
  bindWorkspaceResize,
  previewChatListLayout$,
  resetWorkspaceResize$,
} from "../okou-page/unified-chat-workspace.ts";
import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import { detach, Reason, waitForBrowserPaint } from "../utils.ts";

// Smallest the sidebar may shrink to before its content stops being usable.
export const CHAT_THREAD_PANEL_MIN_WIDTH = 400;
// Width the chat thread keeps so its composer never collapses. The side panel
// gets the rest: a 1440px browser screen is scaled to the panel, so its width
// is what keeps pages legible.
export const CHAT_THREAD_PANEL_MIN_THREAD_WIDTH = 420;
// All workspace panels share the same divider position.
export const CHAT_THREAD_PANEL_DEFAULT_SHARE = 0.55;
export const CHAT_THREAD_PANEL_UNIFIED_DEFAULT_SHARE = 0.455;
const CHAT_THREAD_PANEL_SNAP_PERCENT = 50;
// Asymmetric detent around the 50% midpoint: easy to land on, steady on
// release, and clean to pull away from without jitter at the boundary.
const SNAP_ENTER_DISTANCE = 10;
const SNAP_EXIT_DISTANCE = 18;
// The frame margin the sheet gains when the chat list folds away.
const WORKSPACE_FRAME_GAP = 8;
const KEYBOARD_STEP = 16;
const KEYBOARD_LARGE_STEP = 64;

export type WorkspacePanelWidth =
  | { readonly kind: "px"; readonly value: number }
  | { readonly kind: "percent"; readonly value: number };

const HALF_SPLIT_WIDTH: WorkspacePanelWidth = {
  kind: "percent",
  value: CHAT_THREAD_PANEL_SNAP_PERCENT,
};

function isHalfPercentWidth(width: WorkspacePanelWidth | null): boolean {
  return (
    width !== null &&
    width.kind === "percent" &&
    width.value === CHAT_THREAD_PANEL_SNAP_PERCENT
  );
}

function isSamePanelWidth(
  left: WorkspacePanelWidth | null,
  right: WorkspacePanelWidth | null,
): boolean {
  if (left === right) {
    return true;
  }
  return (
    left !== null &&
    right !== null &&
    left.kind === right.kind &&
    left.value === right.value
  );
}

function parseStoredPanelWidth(
  raw: string | null,
): WorkspacePanelWidth | null {
  if (raw === null) {
    return null;
  }
  const trimmed = raw.trim();
  if (trimmed.endsWith("%")) {
    const percent = Number(trimmed.slice(0, -1));
    return Number.isFinite(percent) && percent > 0 && percent < 100
      ? { kind: "percent", value: percent }
      : null;
  }
  const stored = Number(trimmed);
  return Number.isFinite(stored) && stored >= CHAT_THREAD_PANEL_MIN_WIDTH
    ? { kind: "px", value: stored }
    : null;
}

function formatStoredPanelWidth(width: WorkspacePanelWidth): string {
  return width.kind === "percent"
    ? `${width.value}%`
    : String(Math.round(width.value));
}

const sidebarWidthStorage = localStorageSignals("workspace-panel-width");
const internalLiveSidebarWidth$ = state<WorkspacePanelWidth | null>(null);

export const workspacePanelWidth$ = computed((get) => {
  const live = get(internalLiveSidebarWidth$);
  if (live !== null) {
    return live;
  }
  return parseStoredPanelWidth(get(sidebarWidthStorage.get$));
});

const writeSidebarWidth$ = command(
  ({ set }, width: WorkspacePanelWidth | null) => {
    if (width === null) {
      set(sidebarWidthStorage.clear$);
    } else {
      set(sidebarWidthStorage.set$, formatStoredPanelWidth(width));
    }
    set(internalLiveSidebarWidth$, null);
  },
);

interface SidebarDragGeometry {
  readonly containerRight: number;
  readonly containerWidth: number;
  readonly listWidth: number;
}

interface SidebarDragResult {
  readonly width: WorkspacePanelWidth;
  readonly listWidth: number;
  readonly listHidden: boolean;
  readonly snapped: boolean;
  readonly atMin: boolean;
  readonly atMax: boolean;
}

/**
 * Widening the panel past the thread's minimum takes the room from the chat
 * list, then folds the list away. Every step is computed from the gesture's
 * starting geometry, so dragging back within one gesture restores the list.
 * Near the 50% midpoint of the split pane, a detent snaps to a ratio value so
 * toggling the left sidebar preserves an even 50/50 split.
 */
function sidebarDragLayout(
  geometry: SidebarDragGeometry,
  pointerX: number,
  listFolded: boolean,
  wasSnapped: boolean,
): SidebarDragResult {
  const desired = geometry.containerRight - pointerX;
  const maxWithList =
    geometry.containerWidth - CHAT_THREAD_PANEL_MIN_THREAD_WIDTH;
  const foldedMax =
    geometry.listWidth === 0
      ? maxWithList
      : maxWithList + geometry.listWidth - WORKSPACE_FRAME_GAP;
  const result = (
    width: WorkspacePanelWidth,
    listWidth: number,
    listHidden: boolean,
    snapped: boolean,
  ): SidebarDragResult => {
    const resolvedPx =
      width.kind === "percent"
        ? (geometry.containerWidth * width.value) / 100
        : width.value;
    return {
      width,
      listWidth,
      listHidden,
      snapped,
      atMin: resolvedPx <= CHAT_THREAD_PANEL_MIN_WIDTH,
      atMax: resolvedPx >= foldedMax,
    };
  };
  const halfWidth = geometry.containerWidth / 2;
  const canSnapHalf =
    !(geometry.listWidth > 0 && listFolded) &&
    halfWidth >= CHAT_THREAD_PANEL_MIN_WIDTH &&
    halfWidth <= maxWithList;
  if (canSnapHalf) {
    const snapThreshold = wasSnapped ? SNAP_EXIT_DISTANCE : SNAP_ENTER_DISTANCE;
    if (Math.abs(desired - halfWidth) <= snapThreshold) {
      return result(
        HALF_SPLIT_WIDTH,
        geometry.listWidth,
        geometry.listWidth === 0,
        true,
      );
    }
  }
  const foldWidth = maxWithList + geometry.listWidth - CHAT_LIST_MIN_WIDTH;
  const foldThreshold =
    foldWidth - (listFolded ? CHAT_LIST_RESTORE_DISTANCE : 0);
  if (geometry.listWidth > 0 && desired > foldThreshold) {
    return result(
      {
        kind: "px",
        value: Math.round(
          Math.max(CHAT_THREAD_PANEL_MIN_WIDTH, Math.min(desired, foldedMax)),
        ),
      },
      geometry.listWidth,
      true,
      false,
    );
  }
  if (desired <= maxWithList || geometry.listWidth === 0) {
    return result(
      {
        kind: "px",
        value: Math.round(
          Math.max(
            CHAT_THREAD_PANEL_MIN_WIDTH,
            Math.min(
              desired,
              Math.max(CHAT_THREAD_PANEL_MIN_WIDTH, maxWithList),
            ),
          ),
        ),
      },
      geometry.listWidth,
      geometry.listWidth === 0,
      false,
    );
  }
  return result(
    { kind: "px", value: Math.round(desired) },
    geometry.listWidth - (desired - maxWithList),
    false,
    false,
  );
}

const internalWorkspacePanelResizing$ = state(false);
export const workspacePanelResizing$ = computed((get) => {
  return get(internalWorkspacePanelResizing$);
});

const internalWorkspacePanelSnapped$ = state(false);
export const workspacePanelSnapped$ = computed((get) => {
  return get(internalWorkspacePanelSnapped$);
});

const finishWorkspacePanelResize$ = command(
  async ({ get, set }, signal: AbortSignal, ownerSignal: AbortSignal) => {
    // Persist the terminal sample before page cancellation can interrupt paint.
    const live = get(internalLiveSidebarWidth$);
    if (live !== null) {
      set(writeSidebarWidth$, live);
    }
    set(internalWorkspacePanelSnapped$, false);
    set(commitChatListLayout$);
    // Paint the final coordinate while this gesture still owns transitions.
    await waitForBrowserPaint(signal);
    signal.throwIfAborted();
    // Capture and the mask are already released; now relinquish transitions.
    set(resetWorkspaceResize$);
    await set(refreshWorkspaceLayout$, ownerSignal);
  },
);

const changeSidebarWidth$ = command(
  async (
    { set },
    width: WorkspacePanelWidth | null,
    signal: AbortSignal,
  ) => {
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

    const dragSignal = set(resetWorkspaceResize$, ownerSignal);
    const rect = container.getBoundingClientRect();
    const geometry: SidebarDragGeometry = {
      containerRight: rect.right,
      containerWidth: rect.width,
      // Only a visible left pane can surrender space to this gesture.
      // A right-only page must never change the saved chat layout.
      listWidth: container.closest('[data-chat-list="expanded"]')
        ? set(readChatListWidth$, container)
        : 0,
    };
    let listFolded = geometry.listWidth === 0;
    let snapped = isHalfPercentWidth(get(workspacePanelWidth$));
    const handleRect = handle.getBoundingClientRect();
    // Keep the distance from the seam's centre instead of snapping a wide hit
    // target to the pointer. Non-rendered synthetic handles have no geometry.
    const grabOffset =
      handleRect.width > 0
        ? startX - (handleRect.left + handleRect.width / 2)
        : 0;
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
            snapped,
          );
          listFolded = next.listHidden;
          snapped = next.snapped;
          set(internalWorkspacePanelSnapped$, next.snapped);
          // At a limit the cursor points the only way the divider can still go.
          dragMaskEl.style.cursor = next.atMax
            ? "e-resize"
            : next.atMin
              ? "w-resize"
              : "col-resize";
          if (geometry.listWidth > 0) {
            set(
              previewChatListLayout$,
              next.listWidth === geometry.listWidth ? null : next.listWidth,
              next.listHidden,
              dragSignal,
            );
          }
          if (!isSamePanelWidth(get(internalLiveSidebarWidth$), next.width)) {
            set(internalLiveSidebarWidth$, next.width);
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
          set(internalLiveSidebarWidth$, null);
          set(internalWorkspacePanelSnapped$, false);
          if (geometry.listWidth > 0) {
            set(discardChatListLayout$);
          }
          dragMaskEl.style.cursor = "col-resize";
          set(internalWorkspacePanelResizing$, false);
        },
      },
      dragSignal,
    );
    set(internalWorkspacePanelResizing$, true);
    set(internalWorkspacePanelSnapped$, snapped);
    // Freeze a measurable seam before cancelling an in-flight width animation.
    if (handleRect.width > 0) {
      moveResize(startX);
    }
  },
);

export const workspacePanelResizeHandle = createWorkspaceResizeHandle(
  command(({ get, set }, handle, input, signal) => {
    const container = handle.parentElement;
    if (!container) {
      return;
    }
    if (input === "reset") {
      return set(changeSidebarWidth$, null, signal);
    }
    if ("pointerId" in input) {
      set(startWorkspacePanelResize$, container, handle, input, signal);
      return;
    }
    const containerWidth = container.getBoundingClientRect().width;
    const maxWidth = Math.max(
      CHAT_THREAD_PANEL_MIN_WIDTH,
      containerWidth - CHAT_THREAD_PANEL_MIN_THREAD_WIDTH,
    );
    const current = get(workspacePanelWidth$);
    const defaultShare = get(desktopWorkspaceMode$)
      ? CHAT_THREAD_PANEL_UNIFIED_DEFAULT_SHARE
      : CHAT_THREAD_PANEL_DEFAULT_SHARE;
    const currentPx =
      current === null
        ? Math.max(
            CHAT_THREAD_PANEL_MIN_WIDTH,
            containerWidth * defaultShare,
          )
        : current.kind === "percent"
          ? containerWidth * (current.value / 100)
          : current.value;
    const width = Math.min(currentPx, maxWidth);
    const step = input.shiftKey ? KEYBOARD_LARGE_STEP : KEYBOARD_STEP;
    // The panel sits right of the divider: moving it left widens it.
    const next =
      input.key === "ArrowLeft"
        ? width + step
        : input.key === "ArrowRight"
          ? width - step
          : input.key === "Home"
            ? CHAT_THREAD_PANEL_MIN_WIDTH
            : maxWidth;
    return set(
      changeSidebarWidth$,
      {
        kind: "px",
        value: Math.round(
          Math.min(Math.max(next, CHAT_THREAD_PANEL_MIN_WIDTH), maxWidth),
        ),
      },
      signal,
    );
  }),
);
