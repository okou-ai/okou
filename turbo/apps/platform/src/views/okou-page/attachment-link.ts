import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { classifyMessageArtifact } from "@okouai/api-contracts/validators/message-artifact";
import { isArtifactPreviewSupported } from "../../signals/chat-page/artifact-card-signals.ts";
import type { MouseEvent } from "react";
import { useLastResolved, useSet } from "ccstate-react";
import { artifactDownloadsContract } from "@okouai/api-contracts/client/artifact-downloads";
import { webFilesContract } from "@okouai/api-contracts/client/web-files";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { authenticatedWebFile } from "../../lib/message-url.ts";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
import { resolveApiBase } from "../../signals/api-base.ts";
import { artifactPaywallLocked$ } from "../../signals/okou-page/artifact-paywall.ts";
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";

interface Attachment {
  readonly url: string;
  readonly filename: string;
  readonly contentType?: string;
}

// Only managed identities have a durable download address. Never embed
// credentials, the storage URL or an arbitrary redirect destination.
export function useAttachmentLink(
  file: Attachment | null,
  surface: "attachment_chip" | "hover_card" = "attachment_chip",
) {
  const locked = useLastResolved(artifactPaywallLocked$);
  const showPlans = useSet(openSettingsBillingPlansDialog$);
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
      captureArtifactAction({
        action: "download",
        surface,
        artifact_type: artifactDownloadType(file),
      });
      if (ref && locked) {
        event.preventDefault();
        detach(showPlans("artifact_download", signal), Reason.DomCallback);
      }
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
