import type { Editor } from "@tiptap/core";
import type { Node } from "@tiptap/pm/model";
import { command } from "ccstate";
import { generationTemplateRequestSchema } from "@okouai/api-contracts/validators/chat-threads";
import { findSocialImage } from "@okouai/core/social-image-templates";

export function socialImageFromNode(node: Node) {
  if (node.attrs.templateType !== "illustration") {
    return undefined;
  }
  const parsed = generationTemplateRequestSchema.safeParse(node.attrs.template);
  return parsed.success && parsed.data.type === "illustration"
    ? findSocialImage(parsed.data.selection.illustrationStyleId)
    : undefined;
}

type Selection = NonNullable<ReturnType<typeof findSocialImage>>;
export type SocialImageChip = ReturnType<typeof createSocialImageChip>;

export function createSocialImageChip(
  key: number,
  selection: Selection,
  editor: Editor,
  getPos: () => number | undefined,
) {
  const host = document.createElement("span");
  host.contentEditable = "false";
  host.dataset.composerInlineTemplate = "";
  const remove$ = command(() => {
    const pos = getPos();
    if (pos === undefined) {
      return;
    }
    const node = editor.state.doc.nodeAt(pos);
    if (node && socialImageFromNode(node)?.id === selection.id) {
      editor
        .chain()
        .deleteRange({ from: pos, to: pos + node.nodeSize })
        .focus()
        .run();
    }
  });
  return { key, host, selection, remove$ };
}
