import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import {
  groupSemanticChatEvents,
  semanticChatEventsFromChatEvents,
} from "@okouai/api-contracts/contracts/chat-event-semantics";
import { fnv1a } from "@okouai/core/identity-hash";
import { CONTINUE, SKIP, visit } from "unist-util-visit";
import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import { messageArtifactKey } from "../../views/okou-page/attachment-url.ts";
import type { ArtifactDescriptor } from "./artifact-card-signals.ts";
import { markdownArtifact } from "./markdown-artifacts.ts";
import { mediaImageUrl } from "../image-load.ts";
import {
  classifyChatAttachment,
  previewAttachmentFromUrl,
} from "./parse-body-blocks.ts";
import {
  canonicalUserMessageFileUrl,
  userMessageFileParts,
} from "./user-message-files.ts";

// Never serialize a signed URL. File and reference aliases use the same identity.
export function galleryImageId(url: string) {
  const key = messageArtifactKey(url);
  if (key.startsWith("/api/web/file-url?file_id=")) {
    return "file:" + key.slice("/api/web/file-url?file_id=".length);
  }
  if (key.startsWith("/artifacts/")) {
    return "ref:" + key.slice("/artifacts/".length);
  }
  return "link:" + fnv1a(key);
}

/** Project just the requested semantic turn, without enriching a transcript. */
export function galleryCandidates(
  rows: readonly ChatEventRow[],
  groupId: string,
  mediaGalleryEnabled: boolean,
) {
  const groups = groupSemanticChatEvents(
    semanticChatEventsFromChatEvents(rows.map(chatEventFromRow)),
  );
  const group = groups.allGroups.find(({ events }) => {
    const first = events[0];
    return first?.event.id === groupId || first?.inputOriginId === groupId;
  });
  const candidates = new Map<string, ArtifactDescriptor>();
  function add(item: ArtifactDescriptor) {
    const id = galleryImageId(item.url);
    if (!candidates.has(id)) {
      candidates.set(id, item);
    }
  }
  for (const { event } of group?.events ?? []) {
    if (
      event.eventType === "input.prompt" ||
      event.eventType === "input.rejected"
    ) {
      for (const file of userMessageFileParts(event.userMessage)) {
        const filename = file.filenameSnapshot;
        const { contentType } = file;
        if (classifyChatAttachment({ filename, contentType }) === "image") {
          add({
            kind: "image",
            url: canonicalUserMessageFileUrl(file.fileId),
            filename,
            contentType,
          });
        }
      }
    }
    if (event.eventType !== "output.message" || !event.content) {
      continue;
    }
    // Use the same Markdown rules for bare links, fenced code and linked thumbnails.
    const tree = parseMarkdownTree(event.content, {
      math: true,
      mermaid: true,
    });
    visit(tree, "element", (node) => {
      const item = markdownArtifact(node);
      if (item) {
        if (item.kind === "image" || item.kind === "file") {
          add(item);
        }
        return SKIP;
      }
      // Inline galleries can also contain explicit Markdown images without
      // file extensions. A plain link or linked thumbnail is not an image.
      const src = mediaGalleryEnabled && mediaImageUrl(node);
      if (src) {
        add({
          ...previewAttachmentFromUrl(src),
          kind: "image",
          contentType: "image/*",
        });
      }
      return node.tagName === "a" ? SKIP : CONTINUE;
    });
  }
  return { candidates, shareAvailable: group?.role === "assistant" };
}
