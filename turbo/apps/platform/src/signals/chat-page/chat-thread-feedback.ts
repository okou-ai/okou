import { inSelection } from "../../lib/desktop-menu.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import type { MediaQuote } from "../../lib/media-quote.ts";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-thread-pane-state.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { animationFrame } from "signal-timers";
import { isEditableTarget, matchShortcut } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { readQuoteText } from "../../lib/markdown/quote-selection.ts";
import type {
  ComposerFeedbackSignals,
  FeedbackRange,
  FeedbackSource,
} from "../okou-page/chat-feedback.ts";
import { writeToClipboard } from "../okou-page/clipboard.ts";

import { ASSISTANT_NAME } from "../branding.ts";
import {
  chatThreadMetaMap$,
  eventDrivenChatThreads$,
  type ThreadMeta,
} from "./chat-thread-event-sourcing.ts";
import { onDomEventFn, onRef, resetSignal, withCleanup } from "../utils.ts";
import type {
  ChatForwardTarget,
  ChatForwardContext,
  ChatForwardSelection,
  ChatForwardComposerState,
} from "./chat-forward.ts";

// Assistant messages and other agent-produced content, such as linked email
// drafts, opt into the shared Copy / Quote interaction.
const FEEDBACK_SOURCE_SELECTOR =
  "[data-chat-selection-source], [data-feedback-source]";
const ASSISTANT_GROUP_SELECTOR = '[data-role="assistant"]';
const SELECTION_ACTIONS_DISABLED_SELECTOR =
  "[data-chat-selection-actions-disabled]";
const COARSE_POINTER_QUERY = "(pointer: coarse)";
const CHAT_EVENT_SELECTOR = "[data-chat-scroll-anchor-event-id]";
const THREAD_CONTAINER_SELECTOR = "[data-chat-thread-container-id]";
const CHAT_COMPOSER_SELECTOR = "[data-chat-composer]";
const RUN_CONTAINER_SELECTOR = "[data-chat-run-id]";
const SELECTION_INTERACTION_SELECTOR = "[data-chat-selection-interaction]";
const SELECTION_SCROLL_DISMISS_DISTANCE_PX = 8;

export interface ChatThreadFeedbackSelection {
  readonly canQuote: boolean;
  readonly rect: {
    readonly top: number;
    readonly left: number;
    readonly width: number;
    readonly height: number;
  };
  readonly text: string;
  readonly threadId: string | null;
  readonly runId: string | null;
  readonly eventId?: string;
  readonly range?: FeedbackRange;
  readonly source?: FeedbackSource;
}

interface CapturedFeedbackSelection {
  readonly text: string;
  readonly quote: string;
  // An offscreen passage keeps its identity so scrolling back can restore it.
  readonly rect: ChatThreadFeedbackSelection["rect"] | null;
  readonly scrollReferenceRect: ChatThreadFeedbackSelection["rect"] | null;
  readonly threadId: string | null;
  readonly runId: string | null;
  readonly eventId?: string;
  readonly range?: FeedbackRange;
  readonly source?: FeedbackSource;
}

function isSameFeedbackRange(
  current: FeedbackRange | undefined,
  next: FeedbackRange | undefined,
): boolean {
  return current?.start === next?.start && current?.end === next?.end;
}

function isSameFeedbackSource(
  current: FeedbackSource | undefined,
  next: FeedbackSource | undefined,
): boolean {
  if (current?.type === "artifact" && next?.type === "artifact") {
    return (
      current.fileId === next.fileId &&
      current.filenameSnapshot === next.filenameSnapshot &&
      current.artifactId === next.artifactId
    );
  }
  if (current?.type === "mail" && next?.type === "mail") {
    return (
      current.id === next.id &&
      current.status === next.status &&
      current.sentId === next.sentId
    );
  }
  return current === next;
}

function isSameFeedbackSelection(
  current: CapturedFeedbackSelection,
  next: CapturedFeedbackSelection,
): boolean {
  return (
    current.text === next.text &&
    current.quote === next.quote &&
    current.threadId === next.threadId &&
    current.runId === next.runId &&
    current.eventId === next.eventId &&
    isSameFeedbackRange(current.range, next.range) &&
    isSameFeedbackSource(current.source, next.source)
  );
}

export interface ChatThreadFeedbackSignals {
  readonly selection$: Computed<ChatThreadFeedbackSelection | null>;
  readonly start$: Command<void, []>;
  readonly close$: Command<void, []>;
  readonly copy$: Command<Promise<void>, [AbortSignal]>;
  readonly forwardSelection$: Computed<ChatForwardContext | null>;
  readonly forwardTarget$: Computed<ChatForwardTarget | null>;
  readonly forwardComposer$: Computed<Promise<ChatForwardComposerState> | null>;
  readonly startForward$: Command<
    Promise<boolean>,
    [ChatForwardSelection | null, AbortSignal]
  >;
  readonly closeForward$: Command<void, []>;
  readonly setListenersRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
  readonly setToolbarRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
  readonly setArtifactSourceRef$: Command<
    (() => void) | undefined,
    [HTMLElement | null]
  >;
}

function closestFeedbackSource(node: Node | null): Element | null {
  if (!node) {
    return null;
  }
  const element = node instanceof Element ? node : node.parentElement;
  return element?.closest(FEEDBACK_SOURCE_SELECTOR) ?? null;
}

function closestExpandedFeedbackSource(node: Node | null): Element | null {
  if (!node) {
    return null;
  }
  const element = node instanceof Element ? node : node.parentElement;
  if (element?.closest(SELECTION_ACTIONS_DISABLED_SELECTOR)) {
    return null;
  }
  return (
    element?.closest(ASSISTANT_GROUP_SELECTOR) ??
    element?.closest("[data-feedback-source]") ??
    null
  );
}

function shouldExpandSelectionToAssistantReply(): boolean {
  return !window.matchMedia(COARSE_POINTER_QUERY).matches;
}

function resolveSelectionSource(range: Range): Element | null {
  if (shouldExpandSelectionToAssistantReply()) {
    const startSource = closestExpandedFeedbackSource(range.startContainer);
    const endSource = closestExpandedFeedbackSource(range.endContainer);
    return startSource !== null && startSource === endSource
      ? startSource
      : null;
  }

  const commonSource = closestFeedbackSource(range.commonAncestorContainer);
  if (commonSource) {
    return commonSource;
  }

  // Multi-line selections can report an outer message group as the range's
  // common ancestor even when both endpoints are inside assistant bubbles.
  const startSource = closestFeedbackSource(range.startContainer);
  const endSource = closestFeedbackSource(range.endContainer);
  if (startSource && !endSource && range.endOffset === 0) {
    // Chromium can end a whole-paragraph selection at offset 0 in the
    // following action-area sibling. Accept only that trailing boundary in
    // the same assistant group as the selected content.
    const endElement =
      range.endContainer instanceof Element
        ? range.endContainer
        : range.endContainer.parentElement;
    const startGroup = startSource.closest(ASSISTANT_GROUP_SELECTOR);
    const endGroup = endElement?.closest(ASSISTANT_GROUP_SELECTOR);
    if (startGroup !== null && startGroup === endGroup) {
      return startSource;
    }
  }
  if (!startSource || !endSource) {
    return null;
  }
  if (startSource === endSource) {
    return startSource;
  }

  const startGroup = startSource.closest(ASSISTANT_GROUP_SELECTOR);
  const endGroup = endSource.closest(ASSISTANT_GROUP_SELECTOR);
  return startGroup !== null && startGroup === endGroup ? startSource : null;
}

function resolveSelectionThreadId(source: Element): string | null {
  if (
    source instanceof HTMLElement &&
    source.dataset.feedbackSourceType === "artifact"
  ) {
    // FullscreenPanel owns the portal; its DOM ancestry is not chat ownership.
    return source.dataset.feedbackSourceThreadId ?? null;
  }
  const container = source.closest(THREAD_CONTAINER_SELECTOR);
  if (!(container instanceof HTMLElement)) {
    return null;
  }
  return container.dataset.chatThreadContainerId ?? null;
}

function resolveSelectionRunId(source: Element): string | null {
  const runContainer = source.closest(RUN_CONTAINER_SELECTOR);
  if (!(runContainer instanceof HTMLElement)) {
    return null;
  }
  return runContainer.dataset.chatRunId ?? null;
}

function resolveFeedbackSource(source: Element): FeedbackSource | undefined {
  if (!(source instanceof HTMLElement)) {
    return undefined;
  }
  const type = source.dataset.feedbackSourceType;
  if (type === "artifact") {
    const fileId = source.dataset.feedbackSourceFileId;
    const filenameSnapshot = source.dataset.feedbackSourceFilename;
    const artifactId = source.dataset.feedbackSourceArtifactId;
    return fileId && filenameSnapshot
      ? {
          type,
          fileId,
          filenameSnapshot,
          ...(artifactId ? { artifactId } : {}),
        }
      : undefined;
  }
  const id = source.dataset.feedbackSourceId;
  const status = source.dataset.feedbackSourceStatus;
  const sentId = source.dataset.feedbackSourceSentId;
  if (type !== "mail" || !id || (status !== "draft" && status !== "sent")) {
    return undefined;
  }
  return { type, id, status, ...(sentId ? { sentId } : {}) };
}

function closestChatEvent(node: Node): HTMLElement | null {
  const element = node instanceof Element ? node : node.parentElement;
  const event = element?.closest(CHAT_EVENT_SELECTOR);
  return event instanceof HTMLElement ? event : null;
}

function resolveFeedbackLocation(
  range: Range,
): { readonly eventId: string; readonly range: FeedbackRange } | undefined {
  const startEvent = closestChatEvent(range.startContainer);
  const endEvent = closestChatEvent(range.endContainer);
  if (!startEvent || startEvent !== endEvent) {
    return undefined;
  }
  const eventId = startEvent.dataset.chatScrollAnchorEventId;
  if (!eventId) {
    return undefined;
  }

  const prefixRange = startEvent.ownerDocument.createRange();
  prefixRange.selectNodeContents(startEvent);
  prefixRange.setEnd(range.startContainer, range.startOffset);
  const prefixLength = prefixRange.toString().length;
  const selectedText = range.toString();
  const leadingWhitespace =
    selectedText.length - selectedText.trimStart().length;
  const trailingWhitespace =
    selectedText.length - selectedText.trimEnd().length;
  const start = prefixLength + leadingWhitespace;
  const end = prefixLength + selectedText.length - trailingWhitespace;
  if (end <= start) {
    return undefined;
  }
  return { eventId, range: { start, end } };
}

function hasVisibleArea(rect: DOMRectReadOnly): boolean {
  return rect.width > 0 && rect.height > 0;
}

function rectFromRange(range: Range): ChatThreadFeedbackSelection["rect"] {
  const rects = Array.from(range.getClientRects()).filter(hasVisibleArea);
  if (rects.length === 0) {
    const rect = range.getBoundingClientRect();
    return {
      top: rect.top,
      left: rect.left,
      width: rect.width,
      height: rect.height,
    };
  }

  const top = Math.min(
    ...rects.map((rect) => {
      return rect.top;
    }),
  );
  const left = Math.min(
    ...rects.map((rect) => {
      return rect.left;
    }),
  );
  const right = Math.max(
    ...rects.map((rect) => {
      return rect.right;
    }),
  );
  const bottom = Math.max(
    ...rects.map((rect) => {
      return rect.bottom;
    }),
  );
  return { top, left, width: right - left, height: bottom - top };
}

function visiblePassageRect(
  rect: ChatThreadFeedbackSelection["rect"],
  viewport: DOMRectReadOnly,
): ChatThreadFeedbackSelection["rect"] | null {
  const left = Math.max(rect.left, viewport.left);
  const top = Math.max(rect.top, viewport.top);
  const right = Math.min(rect.left + rect.width, viewport.right);
  const bottom = Math.min(rect.top + rect.height, viewport.bottom);
  return right > left && bottom > top
    ? { top, left, width: right - left, height: bottom - top }
    : null;
}

function readFeedbackSelection(
  artifactOnly: boolean,
): CapturedFeedbackSelection | null {
  const selection = window.getSelection();
  if (!selection || selection.isCollapsed || selection.rangeCount === 0) {
    return null;
  }
  const text = selection.toString().trim();
  if (!text) {
    return null;
  }
  const range = selection.getRangeAt(0);
  const sourceElement = resolveSelectionSource(range);
  if (!sourceElement) {
    return null;
  }
  const source = resolveFeedbackSource(sourceElement);
  const threadId = resolveSelectionThreadId(sourceElement);
  if ((source?.type === "artifact") !== artifactOnly) {
    return null;
  }
  const location =
    source?.type === "artifact" ? undefined : resolveFeedbackLocation(range);
  const rect = rectFromRange(range);
  const viewport = sourceElement
    .closest("[data-scroll-container]")
    ?.getBoundingClientRect();
  return {
    text,
    quote: readQuoteText(range, text),
    rect:
      viewport && hasVisibleArea(viewport)
        ? visiblePassageRect(rect, viewport)
        : rect,
    // Standalone mail and artifact panels retain their scroll dismissal policy.
    scrollReferenceRect: viewport ? null : rect,
    threadId,
    runId:
      source?.type === "artifact" ? null : resolveSelectionRunId(sourceElement),
    ...location,
    ...(source ? { source } : {}),
  };
}

function isSelectionInteractionTarget(target: EventTarget | null): boolean {
  return (
    target instanceof Element &&
    target.closest(SELECTION_INTERACTION_SELECTOR) !== null
  );
}

function createSelectionState(threadId: string, artifactOnly = false) {
  const internalSelection$ = state<CapturedFeedbackSelection | null>(null);
  const pendingCopyCount$ = state(0);
  const resetToolbarSignal$ = resetSignal();
  const selection$ = computed((get): ChatThreadFeedbackSelection | null => {
    const selection = get(internalSelection$);
    return selection?.rect
      ? {
          canQuote: !artifactOnly || !!get(currentLeftThread$),
          rect: selection.rect,
          text: selection.text,
          threadId: selection.threadId,
          runId: selection.runId,
          ...(selection.eventId !== undefined && selection.range !== undefined
            ? { eventId: selection.eventId, range: selection.range }
            : {}),
          ...(selection.source ? { source: selection.source } : {}),
        }
      : null;
  });
  const close$ = command(({ set }) => {
    set(resetToolbarSignal$);
    set(internalSelection$, null);
  });
  const capture$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const selection = readFeedbackSelection(artifactOnly);
    if (!selection || selection.threadId !== threadId) {
      set(close$);
      return;
    }
    const currentSelection = get(internalSelection$);
    if (
      currentSelection &&
      isSameFeedbackSelection(currentSelection, selection)
    ) {
      return;
    }
    set(internalSelection$, selection);
  });
  const reconcileAfterScroll$ = command(({ get, set }) => {
    const currentSelection = get(internalSelection$);
    if (!currentSelection) {
      return;
    }
    const selection = readFeedbackSelection(artifactOnly);
    if (
      !selection ||
      selection.threadId !== threadId ||
      !isSameFeedbackSelection(currentSelection, selection)
    ) {
      set(close$);
      return;
    }
    const reference = currentSelection.scrollReferenceRect;
    const { rect } = selection;
    if (
      reference &&
      rect &&
      Math.hypot(rect.left - reference.left, rect.top - reference.top) >
        SELECTION_SCROLL_DISMISS_DISTANCE_PX
    ) {
      set(close$);
      return;
    }
    if (
      rect?.top !== currentSelection.rect?.top ||
      rect?.left !== currentSelection.rect?.left ||
      rect?.width !== currentSelection.rect?.width ||
      rect?.height !== currentSelection.rect?.height
    ) {
      set(internalSelection$, {
        ...currentSelection,
        rect,
      });
    }
  });
  const copy$ = command(async ({ get, set }, signal: AbortSignal) => {
    const selection = get(internalSelection$);
    if (!selection) {
      return;
    }
    signal.throwIfAborted();
    set(pendingCopyCount$, (count) => {
      return count + 1;
    });
    // eslint-disable-next-line ccstate/no-with-cleanup -- Legacy 20261022: existing withCleanup only; do not add new usages.
    const copied = await withCleanup(writeToClipboard(selection.text), () => {
      set(pendingCopyCount$, (count) => {
        return count - 1;
      });
    });
    signal.throwIfAborted();
    if (copied) {
      if (get(internalSelection$) === selection) {
        set(close$);
      }
      toast.success(
        i18n.t(($) => {
          return $.chat.toasts.copied;
        }),
      );
    }
  });
  return {
    capturedSelection$: computed((get) => {
      return get(internalSelection$);
    }),
    copyPending$: computed((get) => {
      return get(pendingCopyCount$) !== 0;
    }),
    resetToolbarSignal$,
    selection$,
    close$,
    capture$,
    reconcileAfterScroll$,
    copy$,
  };
}

function createStartFeedback(
  selection$: Computed<CapturedFeedbackSelection | null>,
  close$: Command<void, []>,
  feedback: ComposerFeedbackSignals,
) {
  return command(({ get, set }) => {
    const selection = get(selection$);
    if (!selection) {
      return;
    }
    set(feedback.add$, {
      quote: selection.quote,
      ...(selection.eventId !== undefined && selection.range !== undefined
        ? { eventId: selection.eventId, range: selection.range }
        : {}),
      ...(selection.source ? { source: selection.source } : {}),
    });
    set(close$);
  });
}

/**
 * Builds the composer a forward is written in. The thread graph supplies it at
 * construction because that composer is itself built from the thread graph.
 */
export type ChatForwardComposerFactory = (
  target: ChatForwardTarget,
  forward: ChatForwardContext,
  onOptimisticSend: () => void,
  projectId?: string,
) => {
  readonly prepare$: Command<
    ChatForwardComposerState | Promise<ChatForwardComposerState>,
    [AbortSignal]
  >;
};

interface ForwardComposerRequest {
  readonly target: ChatForwardTarget;
  readonly forward: ChatForwardContext;
  readonly projectId?: string;
}

/** The passage quotes its own thread, so its title travels with it. */
function forwardContextFrom(
  selection: ChatForwardSelection,
  source: ThreadMeta,
): ChatForwardContext {
  return {
    ...selection,
    titleSnapshot:
      source.title ??
      i18n.t(($) => {
        return $.chat.newChat;
      }),
  };
}

function showForkSent(): void {
  toast.success(
    i18n.t(($) => {
      return $.chat.fork.sent;
    }),
  );
}

function createForwardState(
  closeSelection$: Command<void, []>,
  createComposer: ChatForwardComposerFactory,
) {
  const preparationResult$ = state<Promise<ChatForwardComposerState> | null>(
    null,
  );
  const request$ = state<
    | (ForwardComposerRequest & {
        /** Ends the forward once the target composer's send is accepted. */
        readonly onOptimisticSend: () => void;
      })
    | null
  >(null);
  const preparation$ = computed((get) => {
    const request = get(request$);
    return request
      ? createComposer(
          request.target,
          request.forward,
          request.onOptimisticSend,
          request.projectId,
        )
      : null;
  });
  const resetTarget$ = resetSignal();
  const forwardSelection$ = computed((get) => {
    return get(request$)?.forward ?? null;
  });
  const forwardTarget$ = computed((get) => {
    return get(request$)?.target ?? null;
  });
  const forwardComposer$ = computed((get) => {
    return get(preparationResult$);
  });
  const closeForward$ = command(({ set }) => {
    set(resetTarget$);
    set(request$, null);
    set(preparationResult$, null);
  });
  // An accepted forward ends the dialog; the member stays on the source thread.
  const finishForward$ = command(({ set }): void => {
    set(closeForward$);
    showForkSent();
  });
  const prepareRequest$ = command(
    async (
      { get, set },
      request: ForwardComposerRequest,
      parentSignal: AbortSignal,
    ) => {
      parentSignal.throwIfAborted();
      set(closeSelection$);
      const signal = set(resetTarget$, parentSignal);
      set(request$, {
        ...request,
        onOptimisticSend: () => {
          set(finishForward$);
        },
      });
      const preparation = get(preparation$);
      if (!preparation) {
        throw new Error("Forward target did not derive its composer");
      }
      const result = set(preparation.prepare$, signal);
      set(preparationResult$, Promise.resolve(result));
      return await result;
    },
  );
  return {
    forwardSelection$,
    forwardTarget$,
    forwardComposer$,
    prepareRequest$,
    closeForward$,
  };
}

function createStartForward(
  selection$: Computed<CapturedFeedbackSelection | null>,
  forward: ReturnType<typeof createForwardState>,
) {
  return command(
    async (
      { get, set },
      response: ChatForwardSelection | null,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const selection = get(selection$);
      const captured: ChatForwardSelection | null =
        response ??
        (selection?.threadId && selection.runId
          ? {
              quote: selection.quote,
              threadId: selection.threadId,
              runId: selection.runId,
              ...(selection.eventId !== undefined &&
              selection.range !== undefined
                ? { eventId: selection.eventId, range: selection.range }
                : {}),
              ...(selection.source ? { source: selection.source } : {}),
            }
          : null);
      if (!captured) {
        return false;
      }
      signal.throwIfAborted();
      const source = get(chatThreadMetaMap$).get(captured.threadId);
      if (!source) {
        throw new Error("Fork source is unavailable");
      }
      await set(
        forward.prepareRequest$,
        {
          target: { title: ASSISTANT_NAME },
          forward: forwardContextFrom(captured, source),
          projectId:
            get(eventDrivenChatThreads$).find((thread) => {
              return thread.id === captured.threadId;
            })?.projectId ?? undefined,
        },
        signal,
      );

      return true;
    },
  );
}

function createToolbarRef({
  resetToolbarSignal$,
  copyPending$,
  close$,
  copy$,
  start$,
}: {
  resetToolbarSignal$: ReturnType<typeof resetSignal>;
  copyPending$: Computed<boolean>;
  close$: Command<void, []>;
  copy$: Command<Promise<void>, [AbortSignal]>;
  start$: Command<void, []>;
}) {
  return onRef(
    command(({ get, set }, el: HTMLElement, signal: AbortSignal) => {
      const toolbarSignal = set(resetToolbarSignal$, signal);
      el.ownerDocument.addEventListener(
        "copy",
        () => {
          // Legacy clipboard writes also dispatch copy. Their command owns
          // success, failure, and closing after the result is available.
          if (get(copyPending$)) {
            return;
          }
          // Leave the native selection and clipboard default action intact.
          set(close$);
        },
        { signal: toolbarSignal },
      );
      el.ownerDocument.addEventListener(
        "keydown",
        onDomEventFn(async (event: KeyboardEvent) => {
          if (toolbarSignal.aborted) {
            return;
          }
          if (
            event.defaultPrevented ||
            event.repeat ||
            event.isComposing ||
            event.keyCode === 229
          ) {
            return;
          }
          if (matchShortcut("escape", event)) {
            event.preventDefault();
            set(close$);
            return;
          }
          if (isEditableTarget(event.target)) {
            return;
          }
          if (matchShortcut("c", event)) {
            event.preventDefault();
            await set(copy$, signal);
            return;
          }
          if (matchShortcut("q", event)) {
            event.preventDefault();
            set(start$);
            return;
          }
          if (matchShortcut("f", event)) {
            const forwardButton = el.querySelector<HTMLButtonElement>(
              'button[aria-keyshortcuts="f"]',
            );
            if (forwardButton && !forwardButton.disabled) {
              event.preventDefault();
              forwardButton.click();
            }
          }
        }),
        { signal: toolbarSignal },
      );
    }),
  );
}

interface SelectionListenerSignals {
  readonly copy$: ChatThreadFeedbackSignals["copy$"];
  readonly start$: ChatThreadFeedbackSignals["start$"];
  readonly startForward$?: ChatThreadFeedbackSignals["startForward$"];
  readonly selection$: Computed<CapturedFeedbackSelection | null>;
  readonly close$: Command<void, []>;
  readonly capture$: Command<void, [AbortSignal]>;
  readonly reconcileAfterScroll$: Command<void, []>;
  readonly isProgrammaticScrollEvent$: Command<boolean, [EventTarget | null]>;
}

function createSelectionMenu({
  copy$,
  selection$,
  capture$,
  start$,
  startForward$,
}: SelectionListenerSignals) {
  return command(
    async ({ get, set }, event: MouseEvent, signal: AbortSignal) => {
      const show = window.okouDesktop?.contextMenu;
      if (
        !show ||
        event.defaultPrevented ||
        !inSelection(event) ||
        (event.target instanceof Element &&
          event.target.closest("input,textarea,[contenteditable=true]"))
      ) {
        return;
      }
      set(capture$, signal);
      const passage = get(selection$);
      if (!passage) {
        return;
      }
      event.preventDefault();
      const fork = passage.runId && startForward$;
      const choice = await show([
        "copySelection",
        "-",
        "quote",
        ...(fork ? ["forkSelection"] : []),
        ...(passage.text.trim().length <= 12 ? ["-", "lookup"] : []),
      ]);
      signal.throwIfAborted();
      if (get(selection$) !== passage) {
        return;
      }
      if (choice?.action === "quote") {
        set(start$);
      }
      if (choice?.action === "copySelection") {
        await set(copy$, signal);
      }
      if (choice?.action === "forkSelection" && fork) {
        await set(fork, null, signal);
      }
    },
  );
}

function listenForSelectionMenu(controls: SelectionListenerSignals) {
  const menu$ = createSelectionMenu(controls);
  return command(({ set }, doc: Document, signal: AbortSignal) => {
    if (window.okouDesktop?.contextMenu) {
      doc.addEventListener(
        "contextmenu",
        onDomEventFn((event: MouseEvent) => {
          return set(menu$, event, signal);
        }),
        { signal },
      );
    }
  });
}

function createListenersRef(controls: SelectionListenerSignals) {
  const listen$ = listenForSelectionMenu(controls);
  return onRef(
    command(({ get, set }, el: HTMLElement, signal: AbortSignal) => {
      const doc = el.ownerDocument;
      set(listen$, doc, signal);
      let mouseSelectionPointerId: number | null = null;
      let mouseSelectionChanged = false;
      let selectionInteractionInProgress = false;
      let scrollReconciliationScheduled = false;
      const resetMouseSelectionGesture = () => {
        mouseSelectionPointerId = null;
        mouseSelectionChanged = false;
      };
      doc.addEventListener(
        "pointerdown",
        (event) => {
          selectionInteractionInProgress = isSelectionInteractionTarget(
            event.target,
          );
          resetMouseSelectionGesture();
          const mouseSelectionStarted =
            event.pointerType === "mouse" &&
            event.button === 0 &&
            event.target instanceof Node &&
            (shouldExpandSelectionToAssistantReply()
              ? closestExpandedFeedbackSource(event.target)
              : closestFeedbackSource(event.target)) !== null;
          if (mouseSelectionStarted) {
            mouseSelectionPointerId = event.pointerId;
            const activeElement = doc.activeElement;
            if (
              activeElement instanceof HTMLElement &&
              activeElement.closest(CHAT_COMPOSER_SELECTOR) !== null
            ) {
              activeElement.blur();
            }
          }
          // A press outside the toolbar dismisses it, and pointerdown is the
          // event that can say so: it opens a gesture, while the toolbar is
          // only ever mounted by one that has ended. A press that lands on a
          // control which keeps the native selection alive — anything that
          // calls `preventDefault` on mousedown — is dismissed here rather
          // than waiting for a selection change that never arrives.
          if (
            get(controls.selection$) !== null &&
            !selectionInteractionInProgress
          ) {
            set(controls.close$);
          }
        },
        { capture: true, signal },
      );
      doc.addEventListener(
        "click",
        () => {
          if (!selectionInteractionInProgress) {
            return;
          }
          // React's button action consumes the snapshot before this document
          // bubble listener releases it. Pointerup is too early: focusing the
          // button may already have cleared the native selection.
          selectionInteractionInProgress = false;
        },
        { signal },
      );
      doc.addEventListener(
        "pointerup",
        (event) => {
          if (event.pointerId !== mouseSelectionPointerId) {
            return;
          }
          // A plain click can retain the old range through pointerup. Only a
          // gesture that actually changed the native selection may open a new
          // toolbar, so no render-frame timing is involved here.
          const selectionChanged = mouseSelectionChanged;
          resetMouseSelectionGesture();
          if (selectionChanged) {
            set(controls.capture$, signal);
          }
        },
        { signal },
      );
      doc.addEventListener(
        "pointercancel",
        (event) => {
          selectionInteractionInProgress = false;
          if (event.pointerId === mouseSelectionPointerId) {
            resetMouseSelectionGesture();
          }
          if (get(controls.selection$) !== null) {
            set(controls.capture$, signal);
          }
        },
        { capture: true, signal },
      );
      doc.addEventListener(
        "selectionchange",
        () => {
          if (mouseSelectionPointerId !== null) {
            // Keep the toolbar stable while a drag evolves; pointerup commits
            // the final range once the gesture has changed it at least once.
            mouseSelectionChanged = true;
            return;
          }
          if (selectionInteractionInProgress) {
            return;
          }
          set(controls.capture$, signal);
        },
        { signal },
      );
      doc.addEventListener(
        "scroll",
        (event) => {
          if (
            get(controls.selection$) === null ||
            isSelectionInteractionTarget(event.target) ||
            set(controls.isProgrammaticScrollEvent$, event.target)
          ) {
            return;
          }
          if (scrollReconciliationScheduled) {
            return;
          }
          scrollReconciliationScheduled = true;
          // Browser scroll events can precede the layout restoration that
          // returns the selected text to its viewport position.
          animationFrame(
            () => {
              scrollReconciliationScheduled = false;
              set(controls.reconcileAfterScroll$);
            },
            { signal },
          );
        },
        { capture: true, passive: true, signal },
      );
    }),
  );
}

export function createChatThreadFeedbackSignals(
  threadId: string,
  feedback: ComposerFeedbackSignals,
  isProgrammaticScrollEvent$: Command<boolean, [EventTarget | null]>,
  createForwardComposer: ChatForwardComposerFactory,
): ChatThreadFeedbackSignals {
  const selection = createSelectionState(threadId);
  const forward = createForwardState(selection.close$, createForwardComposer);
  const start$ = createStartFeedback(
    selection.capturedSelection$,
    selection.close$,
    feedback,
  );
  const startForward$ = createStartForward(
    selection.capturedSelection$,
    forward,
  );
  return {
    ...selectionControls(
      selection,
      start$,
      isProgrammaticScrollEvent$,
      startForward$,
    ),
    forwardSelection$: forward.forwardSelection$,
    forwardTarget$: forward.forwardTarget$,
    forwardComposer$: forward.forwardComposer$,
    startForward$,
    closeForward$: forward.closeForward$,
  };
}

function selectionControls(
  selection: ReturnType<typeof createSelectionState>,
  start$: Command<void, []>,
  isProgrammaticScrollEvent$: Command<boolean, [EventTarget | null]>,
  startForward$?: ChatThreadFeedbackSignals["startForward$"],
) {
  const setToolbarRef$ = createToolbarRef({
    resetToolbarSignal$: selection.resetToolbarSignal$,
    copyPending$: selection.copyPending$,
    close$: selection.close$,
    copy$: selection.copy$,
    start$,
  });
  const setListenersRef$ = createListenersRef({
    copy$: selection.copy$,
    start$,
    startForward$,
    selection$: selection.capturedSelection$,
    close$: selection.close$,
    capture$: selection.capture$,
    reconcileAfterScroll$: selection.reconcileAfterScroll$,
    isProgrammaticScrollEvent$,
  });
  const setArtifactSourceRef$ = onRef(
    command(({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
      signal.addEventListener(
        "abort",
        () => {
          if (get(selection.capturedSelection$)?.source?.type === "artifact") {
            set(selection.close$);
          }
        },
        { once: true },
      );
    }),
  );
  return {
    selection$: selection.selection$,
    close$: selection.close$,
    copy$: selection.copy$,
    start$,
    setListenersRef$,
    setToolbarRef$,
    setArtifactSourceRef$,
  };
}

const manualScroll$ = command(() => {
  return false;
});
const noForward$ = command(() => {
  return Promise.resolve(false);
});
export function createArtifactFeedback(threadId: string) {
  const selection = createSelectionState(threadId, true);
  const start$ = command(({ get, set }) => {
    const passage = get(selection.capturedSelection$);
    const left = get(currentLeftThread$);
    if (!passage || !left) {
      return;
    }
    set(selection.close$);
    set(left.composer.feedback.add$, {
      quote: passage.quote,
      source: passage.source,
    });
  });
  return {
    ...selectionControls(selection, start$, manualScroll$),
    startForward$: noForward$,
  };
}

export const quoteMedia$ = command(
  async (
    { get, set },
    threadId: string,
    media: MediaQuote,
    thumbnail: string | undefined,
    signal: AbortSignal,
  ) => {
    const enabled = (await get(featureSwitches$))[
      FeatureSwitchKey.ChatMediaQuote
    ];
    signal.throwIfAborted();
    if (!enabled) {
      return;
    }
    const left = get(currentLeftThread$);
    const thread =
      left?.threadId === threadId ? left : get(currentRightThread$);
    if (thread?.threadId === threadId) {
      set(thread.composer.draft.addQuotedMedia$, {
        ...media,
        ...(thumbnail && isSafeMediaUrl(thumbnail) ? { thumbnail } : {}),
      });
      thread.composer.editor.editor.commands.focus();
    }
  },
);
