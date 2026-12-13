import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
import { downloadAttachment$ } from "../attachment-download.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { isTextPreviewKind } from "../text-preview.ts";
import type { MarkdownCardRef } from "../chat-page/markdown-card-ref.ts";
import { openAttachmentLightbox$ } from "./attachment-chips.ts";

/** Links use the same preview commands and resource state as artifact cards. */
export const openMarkdownArtifact$ = command(
  async (
    { get, set },
    card: Extract<MarkdownCardRef, { kind: "artifact" }>,
    signal: AbortSignal,
  ) => {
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
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      current.throwIfAborted();
      if (features[FeatureSwitchKey.ChatDirectDownloadUnsupportedFiles]) {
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
    }
    const input = {
      threadId,
      filename,
      contentType,
      url,
      preview: signals,
    };
    set(
      openAttachmentLightbox$,
      kind === "image"
        ? { ...input, kind, sourceEventId: card.eventId }
        : isTextPreviewKind(kind)
          ? { ...input, kind, text$: signals.text$ }
          : { ...input, kind },
      signal,
    );
  },
);
