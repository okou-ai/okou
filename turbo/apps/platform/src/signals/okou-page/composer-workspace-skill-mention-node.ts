import { workspaceSkillMentionSchema } from "@okouai/api-contracts/validators/chat-threads";
import { inlineReferenceVariants } from "@okouai/ui";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { createInlineMentionNode } from "./composer-artifact-mention-node.ts";
import { WORKSPACE_SKILL_MENTION_NODE_NAME } from "./user-message-document-codec.ts";

export function workspaceSkillMentionText(node: ProseMirrorNode): string {
  const parsed = workspaceSkillMentionSchema.parse({
    type: "workspace_skill",
    workspaceId: node.attrs.workspaceId,
    name: node.attrs.name,
    path: node.attrs.path,
    scope: node.attrs.scope,
  });
  return `/${parsed.name}`;
}

export function createWorkspaceSkillMentionNode() {
  return createInlineMentionNode({
    name: WORKSPACE_SKILL_MENTION_NODE_NAME,
    addAttributes() {
      return {
        workspaceId: { default: "" },
        name: { default: "" },
        path: { default: "" },
        scope: { default: "workspace" },
      };
    },
    parseHTML() {
      return [
        {
          tag: "span[data-workspace-skill-mention]",
          getAttrs(element) {
            const parsed = workspaceSkillMentionSchema.safeParse({
              type: "workspace_skill",
              workspaceId: element.dataset.workspaceSkillWorkspaceId,
              name: element.dataset.workspaceSkillMention,
              path: element.dataset.workspaceSkillPath,
              scope: element.dataset.workspaceSkillScope ?? "workspace",
            });
            return parsed.success
              ? {
                  workspaceId: parsed.data.workspaceId,
                  name: parsed.data.name,
                  path: parsed.data.path,
                  scope: parsed.data.scope,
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
          "data-workspace-skill-mention": node.attrs.name,
          "data-workspace-skill-workspace-id": node.attrs.workspaceId,
          "data-workspace-skill-path": node.attrs.path,
          "data-workspace-skill-scope": node.attrs.scope,
          class: inlineReferenceVariants({
            selectable: true,
            className:
              "max-w-full select-none whitespace-nowrap font-mono text-brand-text",
          }),
        },
        workspaceSkillMentionText(node),
      ];
    },
    renderText({ node }) {
      return workspaceSkillMentionText(node);
    },
  });
}
