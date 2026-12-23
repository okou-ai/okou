import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import type { Element, Root } from "hast";
import type { AttachmentPreviewSignals } from "../../signals/attachment-resource-url.ts";
import type {
  EnrichedChatEvent,
  ChatEventGroup,
} from "../../signals/chat-page/chat-event.ts";
import { classifyChatAttachment } from "../../signals/chat-page/parse-body-blocks.ts";
import {
  attachmentFilenameFromUrl,
  messageArtifactKey,
} from "./attachment-url.ts";
import {
  canonicalUserMessageFileUrl,
  userMessageFileParts,
} from "../../signals/chat-page/user-message-files.ts";

export type ImageArtifactNavigationItem = {
  readonly url: string;
  readonly filename: string;
  readonly contentType?: string;
  readonly preview?: AttachmentPreviewSignals;
};

export type ImageArtifactNavigation = {
  readonly next?: ImageArtifactNavigationItem;
  readonly previous?: ImageArtifactNavigationItem;
  readonly role?: ChatEventGroup["role"];
};

type EventImage = ImageArtifactNavigationItem & {
  readonly descriptor$?: ArtifactSignals["descriptor$"];
};
type AddImage = (
  url: string,
  filename: string,
  preview?: AttachmentPreviewSignals,
  descriptor$?: ArtifactSignals["descriptor$"],
  contentType?: string,
) => void;

function collectEventImages(event: EnrichedChatEvent, add: AddImage) {
  if (
    event.eventType === "input.prompt" ||
    event.eventType === "input.rejected"
  ) {
    for (const file of userMessageFileParts(event.userMessage)) {
      if (
        classifyChatAttachment({
          filename: file.filenameSnapshot,
          contentType: file.contentType,
        }) !== "image"
      ) {
        continue;
      }
      const url = canonicalUserMessageFileUrl(file.fileId);
      const rendered = event.userMessageRenderDocument?.parts.find((part) => {
        return part.type === "file" && part.signals.url === url;
      });
      add(
        url,
        file.filenameSnapshot,
        rendered?.type === "file" ? rendered.signals : undefined,
      );
    }
  }
  if (event.tree) {
    visitTreeImages(event.tree, add);
  }
}

/** Walks a rendered body for its artifact images. */
function visitTreeImages(root: Root, add: AddImage): void {
  const visit = (node: Root | Element): void => {
    for (const child of node.children) {
      if (child.type !== "element") {
        continue;
      }
      // Inline row boundaries are purely visual. Include explicit images as
      // well as artifact cards in the original message order.
      if (child.data?.mediaGallery) {
        for (const item of child.data.mediaGallery.items) {
          if (item.kind === "image") {
            add(
              item.url,
              item.card?.signals.filename ??
                attachmentFilenameFromUrl(item.url),
              item.card?.signals,
              undefined,
              item.card ? undefined : "image/*",
            );
          }
        }
        continue;
      }
      const card = child.data?.card;
      if (card !== undefined) {
        if (card.kind !== "artifact") {
          continue;
        }
        const { url, filename, kind } = card.signals;
        if (kind === "image") {
          add(url, filename, card.signals);
        } else if (kind === "file" && card.signals.artifactReads) {
          add(url, filename, card.signals, card.signals.descriptor$);
        }
        continue;
      }
      visit(child);
    }
  };
  visit(root);
}

/** Keep the first occurrence within this turn, including URL aliases. */
export function eventImageCandidates(events: readonly EnrichedChatEvent[]) {
  const candidates = new Map<string, EventImage>();
  const add: AddImage = (url, filename, preview, descriptor$, contentType) => {
    const key = messageArtifactKey(url);
    if (!candidates.has(key)) {
      candidates.set(key, { url, filename, preview, descriptor$, contentType });
    }
  };
  for (const event of events) {
    collectEventImages(event, add);
  }
  return [...candidates.values()];
}

/** The clicked occurrence supplies its group even when two messages link to the same image. */
export function currentEventImageArtifactNavigation(
  group: ChatEventGroup,
  currentUrl: string,
  images: readonly ImageArtifactNavigationItem[],
): ImageArtifactNavigation {
  const currentId = messageArtifactKey(currentUrl);
  const currentIndex = images.findIndex((item) => {
    return messageArtifactKey(item.url) === currentId;
  });

  if (currentIndex === -1) {
    return {};
  }

  return {
    previous: currentIndex > 0 ? images[currentIndex - 1] : undefined,
    next:
      currentIndex < images.length - 1 ? images[currentIndex + 1] : undefined,
    role: group.role,
  };
}
