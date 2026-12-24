import { command, computed, state } from "ccstate";
import {
  refreshChatListLayout$,
  refreshWorkspaceLayout$,
} from "../chat-page/workspace-layout.ts";

import { localStorageSignals } from "../external/local-storage.ts";
import { pageSignal$ } from "../page-signal.ts";
import {
  detach,
  onDomEventFn,
  onRef,
  Reason,
  resetSignal,
  waitForBrowserPaint,
} from "../utils.ts";

// ---------------------------------------------------------------------------
// Unified chat workspace. The chat list, the chat and its side panel share one
// sheet, and the dividers between them remember their widths.
// ---------------------------------------------------------------------------

const CHAT_LIST_DEFAULT_WIDTH = 300;
export const CHAT_LIST_MIN_WIDTH = 240;
export const CHAT_LIST_MAX_WIDTH = 420;
// Once folded, reverse this far past the fold boundary before restoring the
// list, so a small pointer wobble cannot toggle it repeatedly.
export const CHAT_LIST_RESTORE_DISTANCE = 16;
const KEYBOARD_STEP = 16;
const KEYBOARD_LARGE_STEP = 64;

function clampChatListWidth(width: number): number {
  return Math.round(
    Math.min(Math.max(width, CHAT_LIST_MIN_WIDTH), CHAT_LIST_MAX_WIDTH),
  );
}

const chatListHiddenStorage = localStorageSignals("chat-list-hidden");

export const storedChatListHidden$ = computed((get) => {
  return get(chatListHiddenStorage.get$) === "true";
});

export const setStoredChatListHidden$ = command(
  ({ get, set }, hidden: boolean, signal?: AbortSignal) => {
    if (get(storedChatListHidden$) !== hidden) {
      set(chatListHiddenStorage.set$, String(hidden));
      // Preserve synchronous callers while the page or gesture owns geometry work.
      detach(
        set(
          refreshChatListLayout$,
          hidden ? 0 : get(chatListWidth$),
          signal ?? get(pageSignal$),
        ),
        Reason.DomCallback,
        "chat list visibility layout",
      );
    }
  },
);

const chatListWidthStorage = localStorageSignals("chat-list-width");
// A drag shows its width live and writes storage once, when it ends.
const internalLiveChatListWidth$ = state<number | null>(null);

export const chatListWidth$ = computed((get) => {
  const live = get(internalLiveChatListWidth$);
  if (live !== null) {
    return live;
  }
  const stored = Number(get(chatListWidthStorage.get$));
  return Number.isFinite(stored) && stored > 0
    ? clampChatListWidth(stored)
    : CHAT_LIST_DEFAULT_WIDTH;
});

export const setLiveChatListWidth$ = command(
  ({ get, set }, width: number | null, signal?: AbortSignal) => {
    const next = width === null ? null : clampChatListWidth(width);
    if (get(internalLiveChatListWidth$) === next) {
      return;
    }
    set(internalLiveChatListWidth$, next);
    detach(
      set(refreshWorkspaceLayout$, signal ?? get(pageSignal$)),
      Reason.DomCallback,
      "live chat list width layout",
    );
  },
);

export const commitChatListWidth$ = command(({ get, set }) => {
  const live = get(internalLiveChatListWidth$);
  if (live === null) {
    return;
  }
  set(chatListWidthStorage.set$, String(live));
  set(internalLiveChatListWidth$, null);
});

const setChatListWidth$ = command(
  async ({ set }, width: number, signal: AbortSignal) => {
    set(internalLiveChatListWidth$, null);
    set(chatListWidthStorage.set$, String(clampChatListWidth(width)));
    await set(refreshWorkspaceLayout$, signal);
  },
);

const resetChatListWidth$ = command(async ({ set }, signal: AbortSignal) => {
  set(internalLiveChatListWidth$, null);
  set(chatListWidthStorage.clear$);
  set(setStoredChatListHidden$, false, signal);
  await set(refreshWorkspaceLayout$, signal);
});

const resetChatListResize$ = resetSignal();

const internalChatListResizing$ = state(false);
export const chatListResizing$ = computed((get) => {
  return get(internalChatListResizing$);
});

/** A full-page layer that keeps the resize cursor and swallows the gesture. */
export function createResizeMask(attribute: string): HTMLDivElement {
  const element = document.createElement("div");
  element.setAttribute(attribute, "");
  element.setAttribute("aria-hidden", "true");
  Object.assign(element.style, {
    background: "transparent",
    cursor: "col-resize",
    inset: "0",
    position: "fixed",
    touchAction: "none",
    userSelect: "none",
    zIndex: "2147483647",
  });
  return element;
}

/** Both dividers capture before mounting their mask, and commit only once. */
export function bindWorkspaceResize(
  {
    handle,
    pointerId,
    mask,
    axis = "x",
    onMove,
    finish,
    onAbort,
  }: {
    handle: HTMLDivElement;
    pointerId: number;
    mask: HTMLDivElement;
    axis?: "x" | "y";
    onMove: (position: number) => void;
    finish: () => Promise<void> | void;
    onAbort: () => void;
  },
  dragSignal: AbortSignal,
) {
  let finishing = false;
  function releaseCapture() {
    if (handle.hasPointerCapture(pointerId)) {
      handle.releasePointerCapture(pointerId);
    }
  }
  function finishResize(): Promise<void> | void {
    if (dragSignal.aborted || finishing) {
      return;
    }
    finishing = true;
    mask.remove();
    releaseCapture();
    return finish();
  }

  function moveResize(position: number): void {
    if (dragSignal.aborted || finishing || !Number.isFinite(position)) {
      return;
    }
    onMove(position);
  }

  function endResize(event: PointerEvent): Promise<void> | void {
    if (event.pointerId !== pointerId || dragSignal.aborted || finishing) {
      return;
    }
    // Pointerup at the viewport origin is a valid sample.
    if (event.type === "pointerup") {
      moveResize(axis === "y" ? event.clientY : event.clientX);
    }
    return finishResize();
  }

  handle.addEventListener(
    "pointermove",
    onDomEventFn<PointerEvent>((event) => {
      if (event.pointerId !== pointerId || dragSignal.aborted || finishing) {
        return;
      }
      if (event.buttons === 0) {
        return finishResize();
      }
      moveResize(axis === "y" ? event.clientY : event.clientX);
      return;
    }),
    { signal: dragSignal },
  );
  for (const type of [
    "pointerup",
    "pointercancel",
    "lostpointercapture",
  ] as const) {
    handle.addEventListener(type, onDomEventFn(endResize), {
      signal: dragSignal,
    });
  }
  window.addEventListener("blur", onDomEventFn(finishResize), {
    signal: dragSignal,
  });

  dragSignal.addEventListener(
    "abort",
    () => {
      releaseCapture();
      mask.remove();
      onAbort();
    },
    { once: true },
  );

  document.body.append(mask);
  return moveResize;
}

const resizeChatList$ = command(
  (
    { get, set },
    desired: number,
    startedHidden: boolean,
    signal: AbortSignal,
  ) => {
    // A gesture from the collapsed seam starts at zero; a visible list folds
    // as soon as its usable minimum is exhausted.
    const foldWidth = startedHidden ? 0 : CHAT_LIST_MIN_WIDTH;
    const threshold =
      foldWidth + (get(storedChatListHidden$) ? CHAT_LIST_RESTORE_DISTANCE : 0);
    const hidden = desired < threshold;
    set(setLiveChatListWidth$, hidden ? null : desired, signal);
    set(setStoredChatListHidden$, hidden, signal);
    return hidden;
  },
);

const finishChatListResize$ = command(
  async ({ set }, signal: AbortSignal, ownerSignal: AbortSignal) => {
    // Persist the terminal sample before page cancellation can interrupt paint.
    set(commitChatListWidth$);
    // Paint the final coordinate while this gesture still owns transitions.
    await waitForBrowserPaint(signal);
    signal.throwIfAborted();
    // Capture and the mask are already released; now relinquish transitions.
    set(resetChatListResize$);
    await set(refreshWorkspaceLayout$, ownerSignal);
  },
);

const startChatListResize$ = command(
  (
    { get, set },
    handle: HTMLDivElement,
    pointerId: number,
    startX: number,
    ownerSignal: AbortSignal,
  ): void => {
    ownerSignal.throwIfAborted();
    const startedHidden = get(storedChatListHidden$);
    const startWidth = startedHidden ? 0 : get(chatListWidth$);
    const dragSignal = set(resetChatListResize$, ownerSignal);
    handle.setPointerCapture(pointerId);
    const mask = createResizeMask("data-chat-list-resize-mask");

    bindWorkspaceResize(
      {
        handle,
        pointerId,
        mask,
        onMove: (pointerX) => {
          const desired = startWidth + pointerX - startX;
          const hidden = set(
            resizeChatList$,
            desired,
            startedHidden,
            dragSignal,
          );
          mask.style.cursor = hidden
            ? "e-resize"
            : desired >= CHAT_LIST_MAX_WIDTH
              ? "w-resize"
              : "col-resize";
        },
        finish: () => {
          return set(finishChatListResize$, dragSignal, ownerSignal);
        },
        onAbort: () => {
          set(internalChatListResizing$, false);
        },
      },
      dragSignal,
    );
    set(internalChatListResizing$, true);
  },
);

/**
 * The width a separator key moves the chat list to, or null for other keys.
 * A collapsed list reports zero, the separator's minimum: keys toward it keep
 * the list collapsed (zero), and ArrowRight reopens it at its remembered
 * width, as the toggle does.
 */
function chatListKeyWidth(
  key: string,
  width: number,
  step: number,
  hidden: boolean,
): number | null {
  switch (key) {
    case "ArrowLeft": {
      return hidden ? 0 : width - step;
    }
    case "ArrowRight": {
      return hidden ? width : width + step;
    }
    case "Home": {
      return hidden ? 0 : CHAT_LIST_MIN_WIDTH;
    }
    case "End": {
      return CHAT_LIST_MAX_WIDTH;
    }
    default: {
      return null;
    }
  }
}

export const chatListResizeHandleRef$ = onRef(
  command(({ get, set }, handle: HTMLDivElement, mountSignal: AbortSignal) => {
    handle.addEventListener(
      "pointerdown",
      (event) => {
        if (!event.isPrimary || event.button !== 0) {
          return;
        }
        const ownerSignal = AbortSignal.any([mountSignal, get(pageSignal$)]);
        if (ownerSignal.aborted) {
          return;
        }
        // Resizing owns this gesture; do not start native text selection.
        event.preventDefault();
        set(
          startChatListResize$,
          handle,
          event.pointerId,
          event.clientX,
          ownerSignal,
        );
      },
      { signal: mountSignal },
    );
    handle.addEventListener(
      "dblclick",
      onDomEventFn(() => {
        return set(
          resetChatListWidth$,
          AbortSignal.any([mountSignal, get(pageSignal$)]),
        );
      }),
      { signal: mountSignal },
    );
    handle.addEventListener(
      "keydown",
      onDomEventFn<KeyboardEvent>((event) => {
        const signal = AbortSignal.any([mountSignal, get(pageSignal$)]);
        const step = event.shiftKey ? KEYBOARD_LARGE_STEP : KEYBOARD_STEP;
        const next = chatListKeyWidth(
          event.key,
          get(chatListWidth$),
          step,
          get(storedChatListHidden$),
        );
        if (event.key === "Enter") {
          // The focused separator owns Enter as "restore the default width".
          event.preventDefault();
          return set(resetChatListWidth$, signal);
        }
        if (next === null) {
          return;
        }
        // Arrow, Home and End keys resize instead of scrolling the list.
        event.preventDefault();
        if (next === 0) {
          return;
        }
        set(setStoredChatListHidden$, false, signal);
        return set(setChatListWidth$, next, signal);
      }),
      { signal: mountSignal },
    );
  }),
);
