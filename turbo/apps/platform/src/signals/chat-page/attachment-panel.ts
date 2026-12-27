import { createDiagramPanel } from "./diagram-attachment.ts";
import { authenticatedWebFile } from "../../lib/message-url.ts";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { command, computed } from "ccstate";
import {
  artifactChangedPayloadSchema,
  artifactChangedTopic,
} from "@okouai/api-contracts/validators/realtime";
import { setAblyPayloadLoop$ } from "../realtime.ts";
import { selectArtifactPreviewSessions$ } from "../artifact-preview-sessions.ts";
import { createSidebarPreview } from "../artifacts-page/artifact-catalog-preview.ts";
import { apiClient$ } from "../api-client.ts";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import {
  resolveSidebarPreview,
  shouldRefreshArtifactPreview,
} from "../attachment-resource-url.ts";
import { createMessageArtifactReads } from "./chat-artifact-preview.ts";
import type { MermaidDiagramPreviewCommand } from "../mermaid-diagram.ts";
import { isTextPreviewKind } from "../text-preview.ts";
import { uuid } from "zod";
import {
  classifyChatAttachment,
  isPlatformFileUrl,
  previewAttachmentFromUrl,
} from "./parse-body-blocks.ts";
import type { ArtifactRef } from "./thread-panel.ts";
import { canonicalUserMessageFileUrl } from "./user-message-files.ts";

export function attachmentPanelId(url: string) {
  const ref = parseArtifactReference(url, window.location.origin);
  if (ref) {
    return "ref:" + ref.hash + ref.extension;
  }
  const file = authenticatedWebFile(url);
  return file && uuid().safeParse(file.id).success
    ? "file:" + file.id
    : undefined;
}

function attachmentReference(id: string) {
  if (id.startsWith("ref:")) {
    const path = "/artifacts/" + id.slice(4);
    if (parseArtifactReference(path)?.fragment === "") {
      return path;
    }
  }
  if (id.startsWith("file:")) {
    const file = uuid().safeParse(id.slice(5));
    if (file.success) {
      return canonicalUserMessageFileUrl(file.data);
    }
  }
  return undefined;
}

export function createAttachmentPanel(
  threadId: string,
  id: string,
  openDiagram$: MermaidDiagramPreviewCommand,
) {
  const diagram = /^diagram:(\d+):(.+)$/u.exec(id);
  if (diagram) {
    return createDiagramPanel(threadId, diagram[2]!, Number(diagram[1]));
  }
  const directUrl = attachmentReference(id);
  const reads = createMessageArtifactReads(threadId, directUrl);
  const source$ = computed(async (get) => {
    if (!directUrl) {
      return null;
    }
    // Recognizable references can render while the toolbar checks ownership.
    const reference = id.startsWith("ref:");
    const preview = reference ? previewAttachmentFromUrl(directUrl) : undefined;
    if (preview && classifyChatAttachment(preview) !== "file") {
      return preview;
    }
    const detail = await get(reads.detail$);
    return detail
      ? {
          url:
            !reference && isPlatformFileUrl(detail.url)
              ? detail.url
              : directUrl,
          filename: detail.filename,
          contentType: detail.contentType,
          // A published file can use the same stable file ID as a private
          // upload. Only the publication exposes sharing and Drive actions.
          shareAvailable: reference
            ? !!detail.owner
            : !!detail.owner?.artifactId,
        }
      : (preview ?? null);
  });
  const preview$ = computed(async (get) => {
    get(reads.revision$);
    const source = await get(source$);
    return source
      ? resolveSidebarPreview(
          get(apiClient$),
          publicAttachmentUrl(source.url),
          source.contentType,
        )
      : null;
  });
  const baseUrl$ = computed(async (get) => {
    return (await get(source$))?.url ?? location.href;
  });
  const preview = createSidebarPreview(
    preview$,
    baseUrl$,
    openDiagram$,
    threadId,
  );
  const ref$ = computed(async (get): Promise<ArtifactRef | null> => {
    const source = await get(source$);
    if (!source) {
      return source;
    }
    const kind = classifyChatAttachment(source);
    return {
      ...source,
      kind,
      artifactReads: reads,
      resourceUrl$: preview.resourceUrl$,
      imageUrl$: preview.imageUrl$,
      shareUrl$: preview.shareUrl$,
      text$: isTextPreviewKind(kind) ? preview.text$ : undefined,
      markdownTree$: kind === "markdown" ? preview.markdownTree$ : undefined,
    };
  });
  const onChanged$ = command(
    async ({ get, set }, payload: unknown, signal: AbortSignal) => {
      const change = artifactChangedPayloadSchema.safeParse(payload);
      if (!change.success) {
        return false;
      }
      await get(reads.detail$);
      signal.throwIfAborted();
      set(reads.invalidateDetail$, change.data.artifactId);
      return false;
    },
  );
  const setup$ = command(async ({ get, set }, signal: AbortSignal) => {
    const ref = await get(ref$);
    signal.throwIfAborted();
    if (!ref) {
      return;
    }
    if (shouldRefreshArtifactPreview(ref.kind)) {
      set(
        setAblyPayloadLoop$,
        {
          scope: "member",
          topic: artifactChangedTopic,
          loopCommand$: onChanged$,
        },
        signal,
      );
    }
    set(
      selectArtifactPreviewSessions$,
      "sidebar",
      {
        url: ref.url,
        shareAvailable: ref.shareAvailable,
        artifactShareIdentity$: preview.artifactShareIdentity$,
      },
      signal,
    );
  });
  return { ref$, setup$, reads };
}
