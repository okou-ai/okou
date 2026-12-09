import { findChildren } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { command, state, type Command } from "ccstate";
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import type {
  ComposerTemplateAttachment,
  WorkflowComposerSignals,
} from "./tiptap-workflow-composer.ts";

export const WEBSITE_EXAMPLE_CATEGORIES = [
  "all",
  "marketing",
  "booking",
  "services",
  "shop",
] as const;

type WebsiteExampleCategory = (typeof WEBSITE_EXAMPLE_CATEGORIES)[number];

// Only presentation metadata. The API catalog owns the templates, order and media.
export const WEBSITE_EXAMPLE_PURPOSES = {
  "black-slabs": "marketing",
  "blueprint-grid": "booking",
  "coastal-hotel": "marketing",
  "dot-matrix": "services",
  "frame-stack": "marketing",
  "frosted-scatter": "marketing",
  "gallery-wall": "shop",
  "glass-bloom": "marketing",
  "serif-stack": "marketing",
  "sticker-pop": "marketing",
  "warm-cards": "marketing",
} as const satisfies Record<string, Exclude<WebsiteExampleCategory, "all">>;

export function hasWebsiteExampleCopy(
  slug: string,
): slug is keyof typeof WEBSITE_EXAMPLE_PURPOSES {
  return Object.hasOwn(WEBSITE_EXAMPLE_PURPOSES, slug);
}

export function createWebsiteExampleSignals(
  editor: WorkflowComposerSignals["editor"],
  insertTemplate$: WorkflowComposerSignals["insertTemplate$"],
  usePrompt$: Command<Promise<void>, [string, AbortSignal]>,
) {
  const lastChip$ = state<ProseMirrorNode | null>(null);
  const choose$ = command(
    async (
      { get, set },
      selection: {
        readonly template: GenerationTemplateRequest;
        readonly attachment: ComposerTemplateAttachment;
      },
      prompt: string,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      // Only replace the chip inserted by the previous example, even if the
      // draft also contains a manually attached template with the same ID.
      const previous = get(lastChip$);
      const previousPos = previous
        ? findChildren(editor.state.doc, (node) => {
            return node === previous;
          })[0]?.pos
        : undefined;
      if (previousPos !== undefined) {
        editor.commands.setNodeSelection(previousPos);
      } else {
        editor.commands.focus("end");
      }
      const position = editor.state.selection.from;
      set(insertTemplate$, selection.template, selection.attachment);
      set(lastChip$, editor.state.doc.nodeAt(position));
      await set(usePrompt$, prompt, signal);
    },
  );
  return {
    query$: state(""),
    category$: state<WebsiteExampleCategory>("all"),
    choose$,
  };
}
