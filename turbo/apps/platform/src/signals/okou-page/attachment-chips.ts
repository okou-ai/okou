import {
  currentLeftThread$,
  currentRightThread$,
} from "../chat-page/chat-thread-pane-state.ts";
import {
  attachmentPreviewSignalsFor,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import { command, computed, state, type Command } from "ccstate";
import type { ChatAttachment } from "./chat-draft.ts";
import {
  openArtifactSidebar$,
  openThreadArtifactSplitView$,
} from "../chat-page/thread-sidebar-coordinator.ts";
import {
  createMarkdownPreviewTree,
  type MarkdownPreviewTreeComputed,
} from "../markdown-preview-tree.ts";
import type { ArtifactRefInput } from "../chat-page/thread-sidebar.ts";
import { previewAttachmentFromUrl } from "../chat-page/parse-body-blocks.ts";
import {
  createTextPreviewComputed,
  isTextPreviewKind,
  type TextPreviewComputed,
  type TextPreviewKind,
} from "../text-preview.ts";
import { onRef, resetSignal } from "../utils.ts";
import { createObjectUrlResource } from "../object-url-resource.ts";
import { createArtifactDiagramPreviewSignals } from "../artifact-diagram-preview.ts";
import { rootSignal$ } from "../root-signal.ts";
import { createZoomableImageCanvasSignals } from "../zoomable-image-canvas.ts";
import {
  emptyMessageArtifact$,
  type MessageArtifactReads,
} from "../chat-page/chat-artifact-preview.ts";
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

/** The image a viewer hands to the annotation editor. */
export interface AnnotationImage {
  readonly url: string;
  readonly preview?: AttachmentPreviewSignals;
}

/**
 * A composer draft attachment the viewer may mark up. The viewer reads its
 * upload and marks live, and its composer opens the editor on it.
 */
export interface AttachmentAnnotationTarget {
  readonly attachment: ChatAttachment;
  readonly annotate$: Command<void, [ChatAttachment, AnnotationImage]>;
}

type AttachmentImageLightboxInput = AttachmentPreviewSource & {
  readonly kind: "image";
  readonly sourceEventId?: string;
  readonly groupId?: string;
  readonly contentType?: string | undefined;
  readonly artifactKind?: "hosted-site" | "presentation-html" | undefined;
  /** Reuse the initiating surface's already resolved credential. */
  readonly preview?: AttachmentPreviewSignals;
  /**
   * Present only for an image the viewer is allowed to mark up — a composer
   * draft. Artifacts and sent messages open the same lightbox without it, so
   * the annotate affordance simply is not there for something immutable.
   */
  readonly annotationTarget?: AttachmentAnnotationTarget;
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

/**
 * Closes without the exit animation. Handing the screen to the annotation
 * editor used to animate the viewer out while the editor animated in, and the
 * two transitions read as the modal jumping.
 */
export const closeLightboxImmediately$ = command(({ set }) => {
  set(disposeLightboxSession$);
});

/** Hands the previewed draft image to its composer's annotation editor. */
export const annotateLightboxImage$ = command(({ get, set }) => {
  const lightbox = get(internalLightboxState$);
  if (lightbox?.kind !== "image" || !lightbox.annotationTarget) {
    return;
  }
  const { attachment, annotate$ } = lightbox.annotationTarget;
  set(annotate$, attachment, { url: lightbox.url, preview: lightbox.preview });
  // The editor owns the whole surface while it is open, so the read-only
  // viewer steps aside — instantly, or the two dialogs cross-fade and the
  // modal appears to jump.
  set(closeLightboxImmediately$);
});

export const lightboxUrl$ = computed((get) => {
  return get(internalLightboxState$);
});

const lightboxDeletionIdentity$ = computed(async (get) => {
  const preview = get(internalLightboxState$);
  const id = (
    await get(preview?.artifactReads?.detail$ ?? emptyMessageArtifact$)
  )?.owner?.artifactId;
  return id ? { artifactId: id } : null;
});

// Register against the viewing thread before publishing: no observer sees
// an intermediate preview without the selected thread's ownership reads.
const publishLightbox$ = command(
  (
    { get, set },
    input: AttachmentLightboxInput,
    preview: AttachmentPreviewSignals,
    ownerSignal: AbortSignal,
  ) => {
    const entry = { ...input, preview, ...preview, ownerSignal };
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (pane) => {
        return pane?.threadId === entry.threadId;
      },
    );
    set(
      internalLightboxState$,
      thread
        ? {
            ...entry,
            artifactReads: set(
              thread.sidebar.artifactDetails.register$,
              entry.url,
            ),
          }
        : entry,
    );
    set(
      selectArtifactPreviewSessions$,
      "dialog",
      {
        url: entry.url,
        shareAvailable: entry.shareAvailable,
        artifactShareIdentity$: entry.artifactShareIdentity$,
        deletionIdentity: lightboxDeletionIdentity$,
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
  ({ set }, preview: AttachmentLightboxState, signal: AbortSignal) => {
    if (
      set(
        openThreadArtifactSplitView$,
        attachmentSidebarRef(preview),
        preview.threadId,
      )
    ) {
      set(closeLightboxWithDialogExit$, signal);
    }
  },
);

/**
 * File-backed previews let each destination own its object URL lifetime.
 * Pending uploads and standalone previews can opt out of the thread sidebar.
 */
type AttachmentSidebarPreviewInput = AttachmentPreviewSource & {
  readonly groupId?: string;
  readonly threadId?: string;
  readonly filename?: string;
  readonly contentType?: string;
  readonly shareAvailable?: boolean;
  readonly splitViewAvailable?: boolean;
  readonly text$?: TextPreviewComputed;
  readonly preview?: AttachmentPreviewSignals;
};

function attachmentSidebarRef(
  value: AttachmentSidebarPreviewInput,
): ArtifactRefInput {
  const share =
    value.shareAvailable === undefined
      ? {}
      : { shareAvailable: value.shareAvailable };
  if (value.file) {
    return { file: value.file, ...share };
  }
  const attachment = previewAttachmentFromUrl(value.url, value.filename);
  const contentType = value.contentType ?? attachment.contentType;
  return {
    url: value.url,
    groupId: value.groupId,
    filename: value.filename ?? attachment.filename,
    ...(contentType ? { contentType } : {}),
    // The caller's preview content rides along, so the sidebar reuses the
    // already-fetched text instead of fetching its own copy.
    ...(value.text$ ? { text$: value.text$ } : {}),
    ...(value.preview ? { preview: value.preview } : {}),
    ...share,
  };
}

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

export const openAttachmentLightbox$ = command(
  ({ get, set }, value: AttachmentOpenInput, signal: AbortSignal) => {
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
    // Drafts and standalone previews can opt out of the thread sidebar.
    if (
      input.splitViewAvailable !== false &&
      set(openArtifactSidebar$, attachmentSidebarRef(input), input.threadId)
    ) {
      return;
    }
    if (input.kind === "image") {
      set(attachmentLightboxImageCanvasSignals.reset$);
    }
    const owner = set(resetLightboxPreviewSignal$, get(rootSignal$));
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
  },
);

/**
 * The app shell's destination for an expanded Mermaid diagram. The diagram is
 * rendered in the reader's browser, so it has no stable link to share.
 */
export const openDiagramLightbox$ = command(
  ({ set }, file: File, _trigger: HTMLElement, signal: AbortSignal) => {
    set(
      openAttachmentLightbox$,
      { kind: "image", file, shareAvailable: false },
      signal,
    );
  },
);

/**
 * Swap the previewed image without re-opening the dialog. Unlike
 * `openAttachmentLightbox$`, this preserves the current fullscreen state so
 * keyboard/arrow navigation between images does not collapse fullscreen.
 */
export const navigateImageLightbox$ = command(
  (
    { get, set },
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
    const ownerSignal = set(resetLightboxPreviewSignal$, get(rootSignal$));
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
