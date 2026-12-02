import { command, computed, type Computed } from "ccstate";
import type { Element, Root } from "hast";
import type { PresentationDeliveryAction } from "@okouai/api-contracts/contracts/presentation-delivery";

import type { AttachmentPreviewSignals } from "../attachment-resource-url.ts";
import type {
  ArtifactCardSignalsRegistry,
  ArtifactDescriptor,
  ArtifactSignals,
} from "./artifact-card-signals.ts";
import {
  classifyChatAttachment,
  isPreviewableChatUrl,
  previewAttachmentFromUrl,
} from "./parse-body-blocks.ts";

declare module "hast" {
  interface Data {
    /** A video's poster resolves separately from its playback source. */
    videoPosterPreview?: AttachmentPreviewSignals;
    presentationActions$?: Computed<
      Promise<readonly PresentationDeliveryAction[]>
    >;
  }
}

export const defaultPresentationActions: readonly PresentationDeliveryAction[] =
  ["notes", "animation", "video"];

export const emptyPresentationActions$ = computed(() => {
  return Promise.resolve<readonly PresentationDeliveryAction[]>([]);
});

function pptxArtifacts(tree: Root): readonly ArtifactSignals[] {
  const artifacts = new Set<ArtifactSignals>();
  const visit = (node: Root | Element): void => {
    if (
      node.type === "element" &&
      node.data?.card?.kind === "artifact" &&
      node.data.card.signals.filename.toLowerCase().endsWith(".pptx")
    ) {
      artifacts.add(node.data.card.signals);
    }
    for (const child of node.children) {
      if (child.type === "element") {
        visit(child);
      }
    }
  };
  visit(tree);
  return [...artifacts];
}

function presentationActions(
  artifacts: readonly ArtifactSignals[],
): Computed<Promise<readonly PresentationDeliveryAction[]>> {
  return computed(async (get) => {
    const details = await Promise.allSettled(
      artifacts.map((artifact) => {
        return artifact.artifactReads
          ? get(artifact.artifactReads.detail$)
          : Promise.resolve(null);
      }),
    );
    const inspections = details.map((detail) => {
      return detail.status === "fulfilled"
        ? detail.value?.presentationInspection
        : undefined;
    });
    const notesComplete = inspections.every((inspection) => {
      return (
        inspection !== undefined &&
        inspection !== null &&
        inspection.slidesWithNotes === inspection.slideCount
      );
    });
    const animationsPresent = inspections.every((inspection) => {
      return (
        inspection !== undefined &&
        inspection !== null &&
        inspection.slidesWithElementAnimations > 0
      );
    });
    return [
      ...(!notesComplete ? (["notes"] as const) : []),
      ...(!animationsPresent ? (["animation"] as const) : []),
      "video" as const,
    ];
  });
}

function artifactDescriptor(url: unknown): ArtifactDescriptor | undefined {
  if (typeof url !== "string" || !isPreviewableChatUrl(url)) {
    return undefined;
  }
  const attachment = previewAttachmentFromUrl(url);
  return { ...attachment, kind: classifyChatAttachment(attachment) };
}

function markdownArtifact(node: Element): ArtifactDescriptor | undefined {
  const url =
    node.tagName === "a"
      ? node.properties.href
      : node.tagName === "img"
        ? node.properties.src
        : undefined;
  return artifactDescriptor(url);
}

/** Resource identity is shared; each occurrence keeps its Markdown tag and label. */
export const embedMarkdownArtifacts$ = command(
  (
    { set },
    tree: Root,
    registry: ArtifactCardSignalsRegistry,
    threadId: string,
    eventId: string,
  ) => {
    const visitNode = (node: Root | Element, insideLink: boolean): void => {
      for (const child of node.children) {
        if (child.type !== "element" || child.data?.card) {
          continue;
        }
        if (child.tagName === "video") {
          const poster = artifactDescriptor(child.properties.poster);
          if (poster) {
            child.data = {
              ...child.data,
              videoPosterPreview: set(registry.register$, poster),
            };
          }
        }
        const descriptor = markdownArtifact(child);
        if (descriptor) {
          child.data = {
            ...child.data,
            card: {
              kind: "artifact",
              signals: set(registry.register$, descriptor),
              threadId,
              eventId,
            },
            ...(child.tagName === "img" && insideLink
              ? { imageInsideLink: true }
              : undefined),
          };
        }
        visitNode(child, insideLink || child.tagName === "a");
      }
    };
    visitNode(tree, false);
    const presentations = pptxArtifacts(tree);
    if (presentations.length > 0) {
      tree.data = {
        ...tree.data,
        presentationActions$: presentationActions(presentations),
      };
    }
  },
);
