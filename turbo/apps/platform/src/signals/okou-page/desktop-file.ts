import { command } from "ccstate";
import { showDesktopSharing$ } from "../artifact-preview-sessions.ts";
import { navigateGallery$ } from "../chat-page/image-panel.ts";
import type { MarkdownCardRef } from "../chat-page/markdown-card-ref.ts";
import {
  openAttachmentLightbox$,
  type AttachmentOpenInput,
} from "./attachment-chips.ts";
import { openMarkdownArtifact$ } from "./markdown-artifact-preview.ts";

export type DesktopFilePreview =
  | Extract<MarkdownCardRef, { kind: "artifact" }>
  | { kind: "gallery"; imageId: string }
  | { kind: "attachment"; input: AttachmentOpenInput };

export const openDesktopFile$ = command(
  async (
    { set },
    preview: DesktopFilePreview | undefined,
    shareUrl: string | undefined,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (preview?.kind === "artifact") {
      await set(
        openMarkdownArtifact$,
        { ...preview, imagePreviewMode: "sidebar" },
        signal,
      );
    } else if (preview?.kind === "gallery") {
      set(navigateGallery$, preview.imageId);
    } else if (preview?.kind === "attachment") {
      await set(openAttachmentLightbox$, preview.input, signal);
    }
    signal.throwIfAborted();
    if (shareUrl) {
      set(showDesktopSharing$, shareUrl, signal);
    }
  },
);
