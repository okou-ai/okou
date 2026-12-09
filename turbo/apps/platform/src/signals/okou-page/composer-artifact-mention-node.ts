import { artifactMentionSchema } from "@okouai/api-contracts/validators/chat-threads";
import { inlineReferenceVariants } from "@okouai/ui";
import { Node } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { ARTIFACT_MENTION_NODE_NAME } from "./user-message-document-codec.ts";

export function artifactMentionText(node: ProseMirrorNode): string {
  return artifactMentionSchema.parse({
    type: "artifact",
    artifactId: node.attrs.artifactId,
    titleSnapshot: node.attrs.title,
  }).titleSnapshot;
}

export function createInlineMentionNode(
  config: Parameters<typeof Node.create>[0],
) {
  return Node.create({
    group: "inline",
    inline: true,
    atom: true,
    ...config,
  });
}

export function createArtifactMentionNode() {
  return createInlineMentionNode({
    name: ARTIFACT_MENTION_NODE_NAME,
    addAttributes() {
      return { artifactId: { default: "" }, title: { default: "" } };
    },
    parseHTML() {
      return [
        {
          tag: "span[data-artifact-mention]",
          getAttrs(element) {
            const parsed = artifactMentionSchema.safeParse({
              type: "artifact",
              artifactId: element.dataset.artifactMention,
              titleSnapshot: element.dataset.artifactTitle,
            });
            return parsed.success
              ? {
                  artifactId: parsed.data.artifactId,
                  title: parsed.data.titleSnapshot,
                }
              : false;
          },
        },
      ];
    },
    renderHTML({ node }) {
      return [
        "span",
        {
          "data-artifact-mention": node.attrs.artifactId,
          "data-artifact-title": node.attrs.title,
          class: inlineReferenceVariants({
            selectable: true,
            className: "max-w-full select-none whitespace-nowrap",
          }),
        },
        artifactMentionText(node),
      ];
    },
    renderText({ node }) {
      return artifactMentionText(node);
    },
  });
}
