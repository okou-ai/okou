import {
  currentLeftThread$,
  currentRightThread$,
} from "../chat-page/chat-thread-pane-state.ts";
import {
  attachmentPreviewSignalsFor,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import { command, computed, state } from "ccstate";
import {
  setImagePreviewMode$,
  type ImagePreviewMode,
} from "../image-preview-mode.ts";
import {
  openArtifactSidebar$,
  openThreadCatalogArtifact$,
} from "../chat-page/panel-coordinator.ts";
import {
  createMarkdownPreviewTree,
  type MarkdownPreviewTreeComputed,
} from "../markdown-preview-tree.ts";
import { isPlatformFileUrl } from "../chat-page/parse-body-blocks.ts";
import { canonicalUserMessageFileUrl } from "../chat-page/user-message-files.ts";
import { panelSession$ } from "../chat-page/panel-location.ts";
import {
  createTextPreviewComputed,
  isTextPreviewKind,
  type TextPreviewComputed,
  type TextPreviewKind,
} from "../text-preview.ts";
import { onRef, resetSignal } from "../utils.ts";
import { createObjectUrlResource } from "../object-url-resource.ts";
import { createArtifactDiagramPreviewSignals } from "../artifact-diagram-preview.ts";
import { createZoomableImageCanvasSignals } from "../zoomable-image-canvas.ts";
import type { MessageArtifactReads } from "../chat-page/chat-artifact-preview.ts";
import { selectArtifactPreviewSessions$ } from "../artifact-preview-sessions.ts";

// ---------------------------------------------------------------------------
// Lightbox state — tracks which attachment is open in the global preview UI
// ---------------------------------------------------------------------------

interface AttachmentNamedLightboxBase {
  readonly contentType?: string | undefined;
  readonly artifactKind?: "hosted-site" | "presentation-html" | undefined;
  readonly threadId?: string;
  readonly url: string;
  readonly filename: string;
  /** Reuse the initiating surface's already resolved credential. */
  readonly preview?: AttachmentPreviewSignals;
  readonly shareAvailable?: boolean;
  readonly splitViewAvailable?: boolean;
}

type AttachmentTextDocumentLightboxInput = AttachmentNamedLightboxBase & {
  readonly kind: TextPreviewKind;
  readonly text$?: TextPreviewComputed;
};

type AttachmentFramedDocumentLightboxInput = AttachmentNamedLightboxBase & {
  readonly kind: "html" | "pdf";
};

type AttachmentFileLightboxInput = AttachmentNamedLightboxBase & {
  readonly kind: "file";
};

type AttachmentOpenInput =
  | AttachmentImageLightboxInput
  | AttachmentTextDocumentLightboxInput
  | AttachmentFramedDocumentLightboxInput
  | AttachmentFileLightboxInput
  | (AttachmentNamedLightboxBase & { readonly kind: "audio" | "video" });

type AttachmentPreviewSource =
  | { readonly url: string; readonly file?: undefined }
  | { readonly url?: string; readonly file: File };

type AttachmentImageLightboxInput = AttachmentPreviewSource & {
  readonly imagePreviewMode?: ImagePreviewMode;
  readonly kind: "image";
  readonly sourceEventId?: string;
  readonly groupId?: string;
  readonly contentType?: string | undefined;
  readonly artifactKind?: "hosted-site" | "presentation-html" | undefined;
  /** Reuse the initiating surface's already resolved credential. */
  readonly preview?: AttachmentPreviewSignals;
  readonly filename?: string;
  readonly threadId?: string;
  readonly shareAvailable?: boolean;
  readonly splitViewAvailable?: boolean;
};

type AttachmentDocumentLightboxState =
  | (AttachmentNamedLightboxBase & {
      readonly kind: Exclude<TextPreviewKind, "markdown">;
      readonly text$: TextPreviewComputed;
    })
  | (AttachmentNamedLightboxBase & {
      readonly kind: "markdown";
      readonly text$: TextPreviewComputed;
      /** Prepared render tree, diagram signals embedded. */
      readonly markdownTree$: MarkdownPreviewTreeComputed;
    })
  | AttachmentFramedDocumentLightboxInput;

function isTextDocument(
  value: AttachmentOpenInput,
): value is AttachmentTextDocumentLightboxInput {
  return isTextPreviewKind(value.kind);
}

type AttachmentImageLightboxState = Omit<
  AttachmentImageLightboxInput,
  "url"
> & {
  readonly url: string;
  readonly kind: "image";
};

type AttachmentLightboxInput =
  | AttachmentImageLightboxState
  | AttachmentDocumentLightboxState
  | AttachmentFileLightboxInput
  | (AttachmentNamedLightboxBase & { readonly kind: "audio" | "video" });

export type AttachmentLightboxState = AttachmentLightboxInput &
  AttachmentPreviewSignals & {
    /** The owner passed into every subsequent preview surface. */
    readonly preview: AttachmentPreviewSignals;
    readonly artifactReads?: MessageArtifactReads;
    readonly ownerSignal?: AbortSignal;
  };

export const attachmentDiagramPreview = createArtifactDiagramPreviewSignals();

const internalLightboxState$ = state<
  (AttachmentLightboxState & { readonly ownerSignal: AbortSignal }) | null
>(null);
const internalLightboxDialogVisible$ = state(false);
const internalLightboxDialogFullscreen$ = state(false);
const internalLightboxDialogMountToken$ = state(0);
const internalLightboxDialogElement$ = state<HTMLDivElement | null>(null);

export const lightboxDialogInitialFocus$ = command(({ get }) => {
  const dialog = get(internalLightboxDialogElement$);
  // Base UI owns initial focus on open. Images start on their stable canvas
  // owner, while other previews retain their existing dialog focus.
  return (
    dialog?.querySelector<HTMLElement>("[data-image-navigation-owner]") ??
    dialog
  );
});
// The shell disposes its last preview on root shutdown. Swaps, dialog exit
// and a real unmount replace it earlier, independently of the opening view.
const resetLightboxPreviewSignal$ = resetSignal();
export const attachmentLightboxImageCanvasSignals =
  createZoomableImageCanvasSignals();
const disposeLightboxSession$ = command(({ set }) => {
  set(attachmentDiagramPreview.dispose$);
  set(internalLightboxDialogVisible$, false);
  set(internalLightboxDialogFullscreen$, false);
  set(internalLightboxState$, null);
  set(attachmentLightboxImageCanvasSignals.reset$);
  set(resetLightboxPreviewSignal$);
});

export const closeLightboxImmediately$ = command(({ set }) => {
  set(disposeLightboxSession$);
});

export const lightboxUrl$ = computed((get) => {
  return get(internalLightboxState$);
});

const messageArtifactReads$ = command(
  ({ get, set }, threadId: string | undefined, url: string) => {
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (pane) => {
        return pane?.threadId === threadId;
      },
    );
    return thread ? set(thread.cardArtifactDetails.register$, url) : undefined;
  },
);

// Register against the viewing thread before publishing: no observer sees
// an intermediate preview without the selected thread's ownership reads.
const publishLightbox$ = command(
  (
    { set },
    input: AttachmentLightboxInput,
    preview: AttachmentPreviewSignals,
    ownerSignal: AbortSignal,
  ) => {
    const entry = { ...input, preview, ...preview, ownerSignal };
    const artifactReads = set(messageArtifactReads$, entry.threadId, entry.url);
    set(internalLightboxState$, { ...entry, artifactReads });
    set(
      selectArtifactPreviewSessions$,
      "dialog",
      {
        url: entry.url,
        shareAvailable: entry.shareAvailable,
        artifactShareIdentity$: entry.artifactShareIdentity$,
      },
      ownerSignal,
    );
  },
);

export const lightboxDialogVisible$ = computed((get) => {
  return get(internalLightboxDialogVisible$);
});

export const lightboxDialogFullscreen$ = computed((get) => {
  return get(internalLightboxDialogFullscreen$);
});

export const toggleLightboxDialogFullscreen$ = command(({ get, set }) => {
  set(
    internalLightboxDialogFullscreen$,
    !get(internalLightboxDialogFullscreen$),
  );
});

export const completeLightboxDialogExit$ = command(
  ({ get, set }, open: boolean) => {
    if (!open && !get(internalLightboxDialogVisible$)) {
      set(disposeLightboxSession$);
    }
  },
);

export const closeLightboxWithDialogExit$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(resetLightboxPreviewSignal$);
    set(attachmentDiagramPreview.dispose$);
    set(internalLightboxDialogVisible$, false);
  },
);

export const openLightboxInSplitView$ = command(
  async ({ set }, preview: AttachmentLightboxState, signal: AbortSignal) => {
    if (set(openArtifactSidebar$, preview)) {
      set(closeLightboxWithDialogExit$, signal);
      if (preview.kind === "image") {
        await set(setImagePreviewMode$, "sidebar", signal);
      }
    }
  },
);

function imageLightboxState(
  input: AttachmentImageLightboxInput,
  signal: AbortSignal,
): AttachmentImageLightboxState {
  if (!input.file) {
    return input;
  }
  return {
    ...input,
    url: createObjectUrlResource(input.file, signal).url,
    filename: input.filename ?? input.file.name,
  };
}

const chatGroupForImageEvent$ = command(
  ({ get, set }, threadId: string, eventId: string) => {
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (pane) => {
        return pane?.threadId === threadId;
      },
    );
    return thread
      ? set(thread.imageNavigation.openGroupForImage$, eventId)
      : undefined;
  },
);

function withTextPreview(
  value: AttachmentTextDocumentLightboxInput,
  preview: AttachmentPreviewSignals,
): AttachmentDocumentLightboxState {
  const text$ =
    value.text$ ?? createTextPreviewComputed(value.url, preview.resourceUrl$);
  if (value.kind !== "markdown") {
    return { ...value, kind: value.kind, text$ };
  }
  return {
    ...value,
    kind: "markdown",
    text$,
    markdownTree$: createMarkdownPreviewTree(
      text$,
      attachmentDiagramPreview.open$,
      value.threadId,
      { baseUrl: value.url },
    ),
  };
}

const openAttachmentDialog$ = command(({ set }, input: AttachmentOpenInput) => {
  if (input.kind === "image") {
    set(attachmentLightboxImageCanvasSignals.reset$);
  }
  const owner = set(resetLightboxPreviewSignal$);
  set(attachmentDiagramPreview.dispose$);
  const source =
    input.kind === "image" ? imageLightboxState(input, owner) : input;
  set(internalLightboxDialogVisible$, true);
  set(internalLightboxDialogFullscreen$, false);
  const preview = attachmentPreviewSignalsFor(source);
  const ready = isTextDocument(source)
    ? withTextPreview(source, preview)
    : source;
  set(publishLightbox$, ready, preview, owner);
});

// Ordinary message links may have no catalog entry for this viewer.
// They can still be viewed locally, without a restorable panel URL.
const resetLink$ = resetSignal();
const openMessageLink$ = command(
  async ({ get, set }, input: AttachmentOpenInput, signal: AbortSignal) => {
    const { threadId, url } = input;
    const reads = url && set(messageArtifactReads$, threadId, url);
    if (reads && threadId && url) {
      const panel = get(panelSession$);
      const detail = await get(reads.detail$);
      signal.throwIfAborted();
      if (get(panelSession$) !== panel) {
        return;
      }
      // A file URL identifies an exact version, even when its catalog entry
      // has since been republished. Only a site follows the live artifact.
      if (
        detail?.owner &&
        isPlatformFileUrl(url) &&
        set(openArtifactSidebar$, {
          threadId,
          url: canonicalUserMessageFileUrl(detail.owner.fileId),
          kind: input.kind,
        })
      ) {
        return;
      }
      if (detail?.owner?.artifactId) {
        set(
          openThreadCatalogArtifact$,
          threadId,
          detail.owner.artifactId,
          input.kind === "image" ? "image" : undefined,
        );
        return;
      }
    }
    set(openAttachmentDialog$, { ...input, splitViewAvailable: false });
  },
);

export const openAttachmentLightbox$ = command(
  async (
    { set },
    value: AttachmentOpenInput,
    rootSignal: AbortSignal,
    signal: AbortSignal,
  ) => {
    const input =
      value.kind === "image"
        ? {
            ...value,
            groupId:
              value.groupId ??
              (value.sourceEventId && value.threadId
                ? set(
                    chatGroupForImageEvent$,
                    value.threadId,
                    value.sourceEventId,
                  )
                : undefined),
          }
        : value;
    signal.throwIfAborted();
    // A new image or route can cancel this preview, but the member's
    // choice must survive navigation and share one owner across views.
    const saveMode =
      input.kind === "image" && input.imagePreviewMode
        ? set(setImagePreviewMode$, input.imagePreviewMode, rootSignal)
        : undefined;
    const current = set(resetLink$, signal);
    if (input.splitViewAvailable === false || ("file" in input && input.file)) {
      set(openAttachmentDialog$, input);
    } else if (!set(openArtifactSidebar$, input)) {
      await Promise.all([set(openMessageLink$, input, current), saveMode]);
      signal.throwIfAborted();
      return;
    }
    await saveMode;
  },
);

/**
 * The app shell's destination for an expanded Mermaid diagram. The diagram is
 * rendered in the reader's browser, so it has no stable link to share.
 */
export const openDiagramLightbox$ = command(
  ({ set }, file: File, _trigger: HTMLElement, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(resetLink$);
    set(openAttachmentDialog$, { kind: "image", file, shareAvailable: false });
  },
);

/**
 * Swap the previewed image without re-opening the dialog. Unlike
 * `openAttachmentLightbox$`, this preserves the current fullscreen state so
 * keyboard/arrow navigation between images does not collapse fullscreen.
 */
export const navigateImageLightbox$ = command(
  (
    { set },
    value: {
      url: string;
      filename?: string;
      threadId?: string;
      groupId?: string;
      preview?: AttachmentPreviewSignals;
      shareAvailable?: boolean;
      splitViewAvailable?: boolean;
    },
  ) => {
    set(attachmentLightboxImageCanvasSignals.reset$);
    const ownerSignal = set(resetLightboxPreviewSignal$);
    set(attachmentDiagramPreview.dispose$);
    set(
      publishLightbox$,
      { kind: "image", ...value },
      attachmentPreviewSignalsFor(value),
      ownerSignal,
    );
  },
);

// ---------------------------------------------------------------------------
// Global attachment preview mount owner — releases resources on route unmount
// ---------------------------------------------------------------------------

const ownLightboxDialogMount$ = command(
  ({ get, set }, element: HTMLDivElement, signal: AbortSignal) => {
    set(internalLightboxDialogElement$, element);
    const mountToken = get(internalLightboxDialogMountToken$) + 1;
    set(internalLightboxDialogMountToken$, mountToken);
    signal.addEventListener(
      "abort",
      () => {
        set(internalLightboxDialogElement$, null);
        // React can detach and immediately reattach a callback ref during a
        // render or StrictMode check. Defer disposal so that replacement mount
        // can supersede this token; a real route unmount has no replacement.
        queueMicrotask(() => {
          if (get(internalLightboxDialogMountToken$) === mountToken) {
            set(disposeLightboxSession$);
          }
        });
      },
      { once: true },
    );
  },
);

export const lightboxDialogMountRef$ = onRef(ownLightboxDialogMount$);
