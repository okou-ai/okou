import { resolveDiagram$ } from "./diagram-attachment.ts";
import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { command, computed, state } from "ccstate";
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
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../hosted-site-url-changes.ts";
import {
  resolveSidebarPreview,
  shouldRefreshArtifactPreview,
} from "../attachment-resource-url.ts";
import { createMessageArtifactReads } from "./chat-artifact-preview.ts";
import type { MermaidDiagramPreviewCommand } from "../mermaid-diagram.ts";
import { isTextPreviewKind } from "../text-preview.ts";
import { EXIT, visit } from "unist-util-visit";
import { uuid } from "zod";
import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import { queryChatEventDatabase$ } from "../chat-database/signals.ts";
import { galleryImageId } from "./image-gallery.ts";
import { markdownArtifact } from "./markdown-artifacts.ts";
import {
  classifyChatAttachment,
  previewAttachmentFromUrl,
} from "./parse-body-blocks.ts";
import type { ArtifactMetadataRef, ArtifactRef } from "./thread-panel.ts";
import {
  canonicalUserMessageFileUrl,
  userMessageFileParts,
} from "./user-message-files.ts";

// Resolve legacy identifiers from the original message. Never
// accept a URL, signed download parameters or a local object URL from a query.
function fromMessage(
  row: ChatEventRow,
  id: string,
): ArtifactMetadataRef | undefined {
  const event = chatEventFromRow(row);
  if (
    event.eventType === "input.prompt" ||
    event.eventType === "input.rejected"
  ) {
    for (const file of userMessageFileParts(event.userMessage)) {
      if ("file:" + encodeURIComponent(file.fileId) === id) {
        return {
          url: canonicalUserMessageFileUrl(file.fileId),
          filename: file.filenameSnapshot,
          contentType: file.contentType,
          shareAvailable: false,
        };
      }
    }
  }
  if (event.eventType !== "output.message" || !event.content) {
    return;
  }
  let result: ArtifactMetadataRef | undefined;
  visit(
    parseMarkdownTree(event.content, { math: true, mermaid: true }),
    "element",
    (node) => {
      const item = markdownArtifact(node);
      if (item && galleryImageId(item.url) === id) {
        result = { ...item, shareAvailable: true };
        return EXIT;
      }
      return undefined;
    },
  );
  return result;
}

export function attachmentPanelId(url: string) {
  const ref = parseArtifactReference(url, window.location.origin);
  return ref ? "ref:" + ref.hash + ref.extension : galleryImageId(url);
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

const readMessageAttachment$ = command(
  async (
    { set },
    threadId: string,
    id: string,
    signal: AbortSignal,
  ): Promise<ArtifactMetadataRef | undefined> => {
    if (id.startsWith("diagram:")) {
      return set(resolveDiagram$, threadId, id, signal);
    }
    // Only legacy file IDs and URL hashes need the original message.
    if (!id.startsWith("file:") && !id.startsWith("link:")) {
      return;
    }
    for (const consistency of ["cache-only", "catch-up"] as const) {
      const rows = await set(
        queryChatEventDatabase$,
        {
          dataKey: { kind: "chat-event", threadId },
          consistency,
          afterSeqId: null,
        },
        signal,
      );
      signal.throwIfAborted();
      for (const row of [...rows].reverse()) {
        const match = fromMessage(row, id);
        if (match) {
          return match;
        }
      }
    }
    return undefined;
  },
);

/** A direct reference needs no transcript. Only legacy links and diagrams
 * need a command to look up an event or own an object URL. */
export function createAttachmentPanel(
  threadId: string,
  id: string,
  openDiagram$: MermaidDiagramPreviewCommand,
) {
  const directUrl = attachmentReference(id);
  const message$ = state<ArtifactMetadataRef | null | undefined>(undefined);
  const url$ = computed((get) => {
    return directUrl ?? get(message$)?.url;
  });
  const reads = createMessageArtifactReads(threadId, url$);
  const source$ = computed(async (get) => {
    if (!directUrl) {
      return get(message$);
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
          url: directUrl,
          filename: detail.filename,
          contentType: detail.contentType,
          shareAvailable: reference && !!detail.owner,
        }
      : (preview ?? null);
  });
  // Compare the effective address before requesting a grant. Renaming another
  // site must leave the current iframe and its local input intact.
  const currentUrl$ = computed((get) => {
    const url = get(url$);
    return (
      url &&
      currentHostedSiteUrl(publicAttachmentUrl(url), get(hostedSiteUrlChanges$))
    );
  });
  const preview$ = computed(async (get) => {
    get(reads.revision$);
    const url = get(currentUrl$);
    const source = await get(source$);
    return url && source
      ? resolveSidebarPreview(get(apiClient$), url, source.contentType)
      : null;
  });
  const baseUrl$ = computed((get) => {
    return Promise.resolve(get(url$) ?? location.href);
  });
  const preview = createSidebarPreview(
    preview$,
    baseUrl$,
    openDiagram$,
    threadId,
  );
  const resolvedRef$ = computed(
    async (get): Promise<ArtifactRef | null | undefined> => {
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
    },
  );
  const ref$ = computed((get) => {
    // Clear the previous document while looking up a different message.
    return !directUrl && get(message$) === undefined
      ? undefined
      : get(resolvedRef$);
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
    if (!directUrl) {
      const message = await set(readMessageAttachment$, threadId, id, signal);
      signal.throwIfAborted();
      set(message$, message ?? null);
    }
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
