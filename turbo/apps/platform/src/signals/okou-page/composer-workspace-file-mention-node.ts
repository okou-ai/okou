import { workspaceFileMentionSchema } from "@okouai/api-contracts/validators/chat-threads";
import { inlineReferenceVariants } from "@okouai/ui";
import { Node } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { WORKSPACE_FILE_MENTION_NODE_NAME } from "./user-message-document-codec.ts";

export function workspaceFileMentionText(node: ProseMirrorNode): string {
  const parsed = workspaceFileMentionSchema.parse({
    type: "workspace_file",
    workspaceId: node.attrs.workspaceId,
    path: node.attrs.path,
    entryKind: node.attrs.entryKind,
  });
  return `@${parsed.path}`;
}

export function createWorkspaceFileMentionNode() {
  return Node.create({
    name: WORKSPACE_FILE_MENTION_NODE_NAME,
    group: "inline",
    inline: true,
    atom: true,
    addAttributes() {
      return {
        workspaceId: { default: "" },
        path: { default: "" },
        entryKind: { default: "file" },
      };
    },
    parseHTML() {
      return [
        {
          tag: "span[data-workspace-file-mention]",
          getAttrs(element) {
            const parsed = workspaceFileMentionSchema.safeParse({
              type: "workspace_file",
              workspaceId: element.dataset.workspaceFileWorkspaceId,
              path: element.dataset.workspaceFileMention,
              entryKind: element.dataset.workspaceFileKind ?? "file",
            });
            return parsed.success
              ? {
                  workspaceId: parsed.data.workspaceId,
                  path: parsed.data.path,
                  entryKind: parsed.data.entryKind,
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
          "data-workspace-file-mention": node.attrs.path,
          "data-workspace-file-workspace-id": node.attrs.workspaceId,
          "data-workspace-file-kind": node.attrs.entryKind,
          class: inlineReferenceVariants({
            selectable: true,
            className: "max-w-full select-none whitespace-nowrap font-mono",
          }),
        },
        workspaceFileMentionText(node),
      ];
    },
    renderText({ node }) {
      return workspaceFileMentionText(node);
    },
  });
}
