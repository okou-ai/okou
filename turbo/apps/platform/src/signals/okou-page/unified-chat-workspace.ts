import { command, computed, state, type Command } from "ccstate";
import {
  refreshChatListLayout$,
  refreshWorkspaceLayout$,
} from "../chat-page/workspace-layout.ts";

import { desktopWorkspaceMode$ } from "./workspace-sidebar-mode.ts";
import { localStorageSignals } from "../external/local-storage.ts";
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

// Both dividers can borrow space from the chat list. Only the terminal
// sample should change the width or visibility remembered across pages.
const liveChatList$ = state<{ width: number | null; hidden: boolean } | null>(
  null,
);

export const storedChatListHidden$ = computed((get) => {
  return (
    get(liveChatList$)?.hidden ?? get(chatListHiddenStorage.get$) === "true"
  );
});

export const setStoredChatListHidden$ = command(
  ({ get, set }, hidden: boolean, signal: AbortSignal) => {
    if (!signal.aborted && get(storedChatListHidden$) !== hidden) {
      set(chatListHiddenStorage.set$, String(hidden));
      // Preserve synchronous callers while the page or gesture owns geometry work.
      detach(
        set(refreshChatListLayout$, hidden ? 0 : get(chatListWidth$), signal),
        Reason.DomCallback,
        "chat list visibility layout",
      );
    }
  },
);

const chatListWidthStorage = localStorageSignals("chat-list-width");

export const chatListWidth$ = computed((get) => {
  const live = get(liveChatList$);
  if (live && live.width !== null) {
    return live.width;
  }
  const stored = Number(get(chatListWidthStorage.get$));
  return Number.isFinite(stored) && stored > 0
    ? clampChatListWidth(stored)
    : get(desktopWorkspaceMode$)
      ? 288
      : CHAT_LIST_DEFAULT_WIDTH;
});

// The single sidebar may be narrower than its saved preference to leave
// space for the editor. Both dividers start at the actual painted position.
export const readChatListWidth$ = command(({ get }, element: HTMLElement) => {
  if (get(desktopWorkspaceMode$)) {
    const list = element
      .closest('[data-slot="workspace-sheet"]')
      ?.querySelector('[data-sidebar-layout-owner="chat-list"]');
    const measured = list?.getBoundingClientRect().width;
    if (measured !== undefined && measured > 0) {
      return measured;
    }
  }
  return get(chatListWidth$);
});

export const previewChatListLayout$ = command(
  (
    { get, set },
    width: number | null,
    hidden: boolean,
    signal: AbortSignal,
  ) => {
    const next = width === null ? null : clampChatListWidth(width);
    const visibilityChanged = get(storedChatListHidden$) !== hidden;
    if (
      signal.aborted ||
      (!visibilityChanged && (get(liveChatList$)?.width ?? null) === next)
    ) {
      return;
    }
    set(liveChatList$, { width: next, hidden });
    detach(
      visibilityChanged
        ? set(refreshChatListLayout$, hidden ? 0 : get(chatListWidth$), signal)
        : set(refreshWorkspaceLayout$, signal),
      Reason.DomCallback,
      "live chat list layout",
    );
  },
);

export const discardChatListLayout$ = command(({ set }) => {
  set(liveChatList$, null);
});

export const commitChatListLayout$ = command(({ get, set }) => {
  const live = get(liveChatList$);
  if (!live) {
    return;
  }
  if (live.width !== null) {
    set(chatListWidthStorage.set$, String(live.width));
  }
  if (live.hidden !== (get(chatListHiddenStorage.get$) === "true")) {
    set(chatListHiddenStorage.set$, String(live.hidden));
  }
  set(liveChatList$, null);
});

const setChatListWidth$ = command(
  async ({ set }, width: number, signal: AbortSignal) => {
    set(liveChatList$, null);
    set(chatListWidthStorage.set$, String(clampChatListWidth(width)));
    await set(refreshWorkspaceLayout$, signal);
  },
);

const resetChatListWidth$ = command(async ({ set }, signal: AbortSignal) => {
  set(liveChatList$, null);
  set(chatListWidthStorage.clear$);
  set(setStoredChatListHidden$, false, signal);
  await set(refreshWorkspaceLayout$, signal);
});

// Starting a drag on either divider retires the previous gesture before it
// can clear the next gesture's preview after paint.
export const resetWorkspaceResize$ = resetSignal();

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
    set(previewChatListLayout$, hidden ? null : desired, hidden, signal);
    return hidden;
  },
);

const finishChatListResize$ = command(
  async ({ set }, signal: AbortSignal, ownerSignal: AbortSignal) => {
    // Persist the terminal sample before page cancellation can interrupt paint.
    set(commitChatListLayout$);
    // Paint the final coordinate while this gesture still owns transitions.
    await waitForBrowserPaint(signal);
    signal.throwIfAborted();
    // Capture and the mask are already released; now relinquish transitions.
    set(resetWorkspaceResize$);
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
    const dragSignal = set(resetWorkspaceResize$, ownerSignal);
    const startedHidden = get(storedChatListHidden$);
    const startWidth = startedHidden ? 0 : set(readChatListWidth$, handle);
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
          set(discardChatListLayout$);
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

type ResizeInput =
  | { readonly pointerId: number; readonly startX: number }
  | "reset"
  | {
      readonly key: "ArrowLeft" | "ArrowRight" | "Home" | "End";
      readonly shiftKey: boolean;
    };

// A divider survives page changes. Each input belongs to the page receiving
// it, but removing the divider must also release a held pointer immediately.
export function createWorkspaceResizeHandle(
  resize$: Command<
    void | Promise<void>,
    [HTMLDivElement, ResizeInput, AbortSignal]
  >,
) {
  const mounted$ = state<HTMLDivElement | null>(null);
  const resetInput$ = resetSignal();
  const ref$ = onRef(
    command(({ get, set }, handle: HTMLDivElement, signal: AbortSignal) => {
      set(resetInput$);
      set(mounted$, handle);
      signal.addEventListener(
        "abort",
        () => {
          if (get(mounted$) === handle) {
            set(mounted$, null);
            set(resetInput$);
          }
        },
        { once: true },
      );
    }),
  );
  const input$ = command(
    (
      { get, set },
      handle: HTMLDivElement,
      input: ResizeInput,
      signal: AbortSignal,
    ) => {
      if (signal.aborted || get(mounted$) !== handle) {
        return;
      }
      return set(resize$, handle, input, set(resetInput$, signal));
    },
  );
  return { ref$, input$ };
}

export const chatListResizeHandle = createWorkspaceResizeHandle(
  command(({ get, set }, handle, input, signal) => {
    if (input === "reset") {
      return set(resetChatListWidth$, signal);
    }
    if ("pointerId" in input) {
      set(startChatListResize$, handle, input.pointerId, input.startX, signal);
      return;
    }
    const next = chatListKeyWidth(
      input.key,
      set(readChatListWidth$, handle),
      input.shiftKey ? KEYBOARD_LARGE_STEP : KEYBOARD_STEP,
      get(storedChatListHidden$),
    );
    if (next === null || next === 0) {
      return;
    }
    set(setStoredChatListHidden$, false, signal);
    return set(setChatListWidth$, next, signal);
  }),
);
