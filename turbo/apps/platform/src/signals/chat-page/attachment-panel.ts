import { resolveDiagram$ } from "./diagram-attachment.ts";
import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { command } from "ccstate";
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
import type {
  ArtifactMetadataRef,
  ThreadPanelSignals,
} from "./thread-panel.ts";
import {
  canonicalUserMessageFileUrl,
  userMessageFileParts,
} from "./user-message-files.ts";

// Resolve upload metadata and legacy links from the original message. Never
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

const resolveAttachment$ = command(
  async (
    { get, set },
    threadId: string,
    id: string,
    panel: ThreadPanelSignals,
    signal: AbortSignal,
  ): Promise<ArtifactMetadataRef | undefined> => {
    if (id.startsWith("diagram:")) {
      return set(resolveDiagram$, threadId, id, signal);
    }
    const url = attachmentReference(id);
    if (url && id.startsWith("ref:")) {
      // A recognizable extension is enough to start the viewer. Its toolbar
      // waits for the independent ownership and sharing reads.
      const preview = previewAttachmentFromUrl(url);
      if (classifyChatAttachment(preview) !== "file") {
        return preview;
      }
      const reads = set(panel.artifactDetails.register$, url);
      const [result] = await Promise.allSettled([get(reads.detail$)]);
      signal.throwIfAborted();
      const detail = result.status === "fulfilled" ? result.value : null;
      return detail
        ? {
            url,
            filename: detail.filename,
            contentType: detail.contentType,
            shareAvailable: !!detail.owner,
          }
        : preview;
    }
    // Only resolve non-UUID file IDs from an
    // authenticated event that names the same upload.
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
    return url ? previewAttachmentFromUrl(url) : undefined;
  },
);

export const setupAttachmentPanel$ = command(
  async (
    { set },
    threadId: string,
    id: string,
    panel: ThreadPanelSignals,
    signal: AbortSignal,
  ) => {
    set(panel.artifactDetails.restartRequests$, signal);
    const ref = await set(resolveAttachment$, threadId, id, panel, signal);
    signal.throwIfAborted();
    if (ref) {
      set(panel.openAttachment$, ref, signal);
    }
    return Boolean(ref);
  },
);
