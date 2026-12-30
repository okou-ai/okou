import { rootSignal$ } from "../../signals/root-signal.ts";
import { openAttachmentLightbox$ } from "../../signals/okou-page/attachment-chips.ts";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { classifyMessageArtifact } from "@okouai/api-contracts/validators/message-artifact";
import { isArtifactPreviewSupported } from "../../signals/chat-page/artifact-card-signals.ts";
import type { MouseEvent } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { artifactDownloadsContract } from "@okouai/api-contracts/client/artifact-downloads";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { authenticatedWebFile } from "../../lib/message-url.ts";
import { resolveApiBase } from "../../signals/api-base.ts";
import { artifactPaywallLocked$ } from "../../signals/okou-page/artifact-paywall.ts";
import { activateAttachmentLink$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";

export function useOpenAttachmentPreview() {
  const open = useSet(openAttachmentLightbox$);
  const rootSignal = useGet(rootSignal$);
  const signal = useViewSignal();
  return (input: Parameters<typeof open>[0]) => {
    detach(open(input, rootSignal, signal), Reason.DomCallback);
  };
}

interface Attachment {
  readonly url: string;
  readonly filename: string;
  readonly contentType?: string;
}

// Only managed identities have a durable download address. Never embed
// credentials, the storage URL or an arbitrary redirect destination.
export function useAttachmentLink(
  file: Attachment | null,
  hoverCardKey?: string,
) {
  const locked = useLastResolved(artifactPaywallLocked$);
  const activate = useSet(activateAttachmentLink$);
  const signal = useViewSignal();
  if (!file) {
    return null;
  }
  const ref = parseArtifactReference(file.url, location.origin);
  const upload = authenticatedWebFile(file.url);
  if (!ref && !upload) {
    return null;
  }
  const url = new URL(
    ref
      ? artifactDownloadsContract.attachment.path.replace(
          ":reference",
          ref.hash + ref.extension,
        )
      : webFilesContract.attachment.path,
    resolveApiBase(),
  );
  if (upload) {
    url.searchParams.set("file_id", upload.id);
  }
  return {
    href: url.href,
    onClick(event: MouseEvent<HTMLElement>) {
      if (event.defaultPrevented) {
        return;
      }
      const blocked = Boolean(ref && locked);
      if (blocked) {
        event.preventDefault();
      }
      detach(
        activate({ ...file, hoverCardKey, locked: blocked }, signal),
        Reason.DomCallback,
      );
    },
  };
}

export function useCatalogAttachmentLink(artifact: ArtifactSummary) {
  const filename = artifact.title;
  return useAttachmentLink(
    artifact.kind === "file" &&
      artifact.sourceUrl &&
      !isArtifactPreviewSupported({
        filename,
        kind: classifyMessageArtifact({ filename }),
      })
      ? { filename, url: artifact.sourceUrl }
      : null,
  );
}
