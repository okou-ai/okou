import { transferVideoPosition$ } from "../artifact-video-frame.ts";
import { imagePreviewMode$ } from "../image-preview-mode.ts";
import { openSettingsBillingPlansDialog$ } from "./settings/settings-dialog.ts";
import { command } from "ccstate";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
import { closeArtifactHoverCard$ } from "../artifact-hover-card.ts";
import { downloadAttachment$ } from "../attachment-download.ts";
import type { ArtifactKind } from "../chat-page/artifact-card-signals.ts";
import { isTextPreviewKind } from "../text-preview.ts";
import type { MarkdownCardRef } from "../chat-page/markdown-card-ref.ts";
import {
  openAttachmentLightbox$,
  openMessageImage$,
  type MessageImage,
} from "./attachment-chips.ts";

/** Links use the same preview commands and resource state as artifact cards. */
export const openMessageAttachment$ = command(
  async (
    { get, set },
    target: (Extract<MarkdownCardRef, { kind: "artifact" }> | MessageImage) & {
      readonly imagePreviewMode?: "sidebar";
      readonly player?: HTMLVideoElement | null;
    },
    signal: AbortSignal,
  ) => {
    // Capture the choice before resolving an untyped link's file details.
    const { imagePreviewMode, player, ...card } = target;
    const dialog =
      imagePreviewMode !== "sidebar" && get(imagePreviewMode$) === "dialog";
    if (card.kind === "image") {
      await set(openMessageImage$, card, dialog, signal);
      return;
    }
    const { signals, threadId } = card;
    const current = signals.artifactReads
      ? set(signals.artifactReads.beginOpen$, signal)
      : signal;
    const { url } = signals;
    // A reference may omit its extension. The detail discriminant selects the reader.
    const display =
      signals.kind === "file" ? await get(signals.descriptor$) : signals;
    const previewSupported =
      signals.kind === "file"
        ? await get(signals.previewSupported$)
        : signals.previewSupported;
    current.throwIfAborted();
    const { kind, filename, contentType } = display;
    if (!previewSupported) {
      signal.throwIfAborted();
      captureArtifactAction({
        action: "download",
        surface: "attachment_chip",
        artifact_type: artifactDownloadType({
          filename,
          contentType,
          previewKind: kind,
        }),
      });
      await set(downloadAttachment$, { filename, url }, signal);
      return;
    }
    if (kind === "video") {
      set(transferVideoPosition$, url, player);
    }
    const input = {
      threadId,
      filename,
      contentType,
      url,
      preview: signals,
    };
    if (kind === "image") {
      await set(
        openMessageImage$,
        { ...input, kind, eventId: card.eventId },
        dialog,
        current,
      );
    } else {
      await set(
        openAttachmentLightbox$,
        isTextPreviewKind(kind)
          ? { ...input, kind, text$: signals.text$ }
          : { ...input, kind },
        current,
      );
    }
  },
);

export const openArtifactHoverCardPreview$ = command(
  async (
    { set },
    hoverCardKey: string,
    card: Extract<MarkdownCardRef, { kind: "artifact" }>,
    signal: AbortSignal,
  ) => {
    set(closeArtifactHoverCard$, hoverCardKey);
    await set(openMessageAttachment$, card, signal);
  },
);

export const downloadArtifactHoverCard$ = command(
  async (
    { set },
    args: {
      readonly hoverCardKey: string;
      readonly filename: string;
      readonly url: string;
      readonly contentType: string | undefined;
      readonly artifactKind: "hosted-site" | "presentation-html" | undefined;
      readonly previewKind: ArtifactKind;
    },
    signal: AbortSignal,
  ) => {
    set(closeArtifactHoverCard$, args.hoverCardKey);
    captureArtifactAction({
      action: "download",
      surface: "hover_card",
      artifact_type: artifactDownloadType({
        filename: args.filename,
        contentType: args.contentType,
        artifactKind: args.artifactKind,
        previewKind: args.previewKind,
      }),
    });
    await set(
      downloadAttachment$,
      { filename: args.filename, url: args.url },
      signal,
    );
  },
);

/** Native downloads keep their anchor. Only a locked managed file needs routing. */
export const activateAttachmentLink$ = command(
  async (
    { set },
    args: {
      hoverCardKey: string | undefined;
      locked: boolean;
      filename: string;
      contentType?: string;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    captureArtifactAction({
      action: "download",
      surface:
        args.hoverCardKey === undefined ? "attachment_chip" : "hover_card",
      artifact_type: artifactDownloadType(args),
    });
    if (args.hoverCardKey !== undefined) {
      set(closeArtifactHoverCard$, args.hoverCardKey);
    }
    if (args.locked) {
      await set(openSettingsBillingPlansDialog$, "artifact_download", signal);
    }
  },
);
