import type { Editor } from "@tiptap/core";
import type { Node } from "@tiptap/pm/model";
import { command, state } from "ccstate";
import { generationTemplateRequestSchema } from "@okouai/api-contracts/validators/chat-threads";
import {
  SOCIAL_FORMATS,
  findSocialImage,
  socialImageSelection,
  type SocialFormat,
} from "@okouai/core/social-image-templates";

export function socialImageFromNode(node: Node) {
  if (node.attrs.templateType !== "illustration") {
    return undefined;
  }
  const parsed = generationTemplateRequestSchema.safeParse(node.attrs.template);
  return parsed.success && parsed.data.type === "illustration"
    ? findSocialImage(parsed.data.selection.illustrationStyleId)
    : undefined;
}

type Selection = ReturnType<typeof socialImageSelection>;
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
  const preview$ = state<SocialFormat>(selection.format);
  const platform$ = state<SocialFormat["platform"]>(selection.format.platform);
  const reset$ = command(({ set }) => {
    set(platform$, selection.format.platform);
    set(preview$, selection.format);
  });
  const selectPlatform$ = command(
    ({ set }, platform: SocialFormat["platform"]) => {
      const first = SOCIAL_FORMATS.find((row) => {
        return row.platform === platform;
      });
      if (!first) {
        return;
      }
      set(platform$, platform);
      set(
        preview$,
        platform === selection.format.platform ? selection.format : first,
      );
    },
  );
  // The editor owns the committed choice, including undo, draft restore and send.
  const choose$ = command((_, format: SocialFormat | null) => {
    const pos = getPos();
    if (pos === undefined) {
      return;
    }
    const node = editor.state.doc.nodeAt(pos);
    if (!node || socialImageFromNode(node)?.id !== selection.id) {
      return;
    }
    if (!format) {
      editor
        .chain()
        .deleteRange({ from: pos, to: pos + node.nodeSize })
        .focus()
        .run();
      return;
    }
    const next = socialImageSelection(selection.design, format);
    editor.view.dispatch(
      editor.state.tr.setNodeMarkup(pos, undefined, {
        ...node.attrs,
        template: {
          type: "illustration",
          selection: { illustrationStyleId: next.id },
        },
        previewImageUrl: next.url,
      }),
    );
    editor.view.focus();
  });
  return {
    key,
    host,
    selection,
    preview$,
    platform$,
    reset$,
    selectPlatform$,
    choose$,
  };
}
