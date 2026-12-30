import { findChildren } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { command, computed, state, type Command } from "ccstate";
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import type {
  ComposerTemplateAttachment,
  WorkflowComposerSignals,
} from "./tiptap-workflow-composer.ts";

export const WEBSITE_EXAMPLE_CATEGORIES = [
  "all",
  "product",
  "booking",
  "services",
  "shop",
  "holiday",
] as const;

export type WebsiteExampleCategory =
  (typeof WEBSITE_EXAMPLE_CATEGORIES)[number];

// Only presentation metadata. The API catalog owns the templates, order and
// media; a catalog website is an example once it has a purpose here and its
// localized copy.
export const WEBSITE_EXAMPLE_PURPOSES = {
  "beauty-mistgallery": "shop",
  "beauty-pleat": "booking",
  "beauty-riot": "shop",
  "black-slabs": "product",
  "blueprint-grid": "booking",
  "coastal-hotel": "product",
  "consumer-ember": "shop",
  "consumer-limelight": "shop",
  "consumer-penumbra": "shop",
  "creative-driftwall": "services",
  "creative-orbit": "services",
  "creative-tearline": "services",
  "creator-overprint": "services",
  "creator-posterfield": "product",
  "creator-signature": "booking",
  "culture-stickerbomb": "booking",
  "culture-stillwater": "product",
  "culture-understory": "product",
  "dot-matrix": "services",
  "events-bigtop": "booking",
  "events-cobalt": "booking",
  "events-frieze": "booking",
  "frame-stack": "product",
  "frosted-scatter": "product",
  "gallery-wall": "shop",
  "glass-bloom": "product",
  "health-cadence": "booking",
  "health-monochrome": "services",
  "health-nimbus": "booking",
  "hotel-cumulus": "booking",
  "hotel-daylight": "booking",
  "hotel-nocturne": "booking",
  "professional-casefile": "services",
  "professional-halftone": "services",
  "professional-tessera": "services",
  "realestate-axon": "product",
  "realestate-loomlight": "product",
  "realestate-sunprint": "booking",
  "restaurant-roundel": "booking",
  "restaurant-stacker": "booking",
  "restaurant-tideglass": "booking",
  "saas-beamline": "product",
  "saas-glassline": "product",
  "saas-sounding": "product",
  "serif-stack": "product",
  "sticker-pop": "product",
  "warm-cards": "product",
} as const satisfies Record<
  string,
  Exclude<WebsiteExampleCategory, "all" | "holiday">
>;

export function hasWebsiteExampleCopy(
  slug: string,
): slug is keyof typeof WEBSITE_EXAMPLE_PURPOSES {
  return Object.hasOwn(WEBSITE_EXAMPLE_PURPOSES, slug);
}

export function createWebsiteExampleSignals(
  editor: WorkflowComposerSignals["editor"],
  insertTemplate$: WorkflowComposerSignals["insertTemplate$"],
  usePrompt$: Command<Promise<void>, [string, boolean, AbortSignal]>,
) {
  const lastChip$ = state<ProseMirrorNode | null>(null);
  const choose$ = command(
    async (
      { get, set },
      selection: {
        readonly template: GenerationTemplateRequest;
        readonly attachment: ComposerTemplateAttachment;
      } | null,
      prompt: string,
      keepOpen: boolean,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      // Only replace or clear the chip inserted by the previous example, even
      // if the draft also contains a manually attached template with the same ID.
      const previous = get(lastChip$);
      const previousPos = previous
        ? findChildren(editor.state.doc, (node) => {
            return node === previous;
          })[0]?.pos
        : undefined;
      if (selection === null) {
        if (previousPos !== undefined && previous) {
          editor
            .chain()
            .deleteRange({
              from: previousPos,
              to: previousPos + previous.nodeSize,
            })
            .run();
        }
        set(lastChip$, null);
      } else {
        if (previousPos !== undefined) {
          editor.commands.setNodeSelection(previousPos);
        } else {
          editor.commands.focus("end");
        }
        const position = editor.state.selection.from;
        set(insertTemplate$, selection.template, selection.attachment);
        set(lastChip$, editor.state.doc.nodeAt(position));
      }
      await set(usePrompt$, prompt, keepOpen, signal);
    },
  );
  const query$ = state("");
  const category$ = state<WebsiteExampleCategory>("all");
  const resetFilters$ = command(({ set }) => {
    set(category$, "all");
    set(query$, "");
  });
  return {
    query$: computed((get) => {
      return get(query$);
    }),
    search$: command(({ set }, query: string) => {
      set(query$, query);
    }),
    category$: computed((get) => {
      return get(category$);
    }),
    selectCategory$: command(({ set }, category: WebsiteExampleCategory) => {
      set(category$, category);
    }),
    resetFilters$,
    choose$,
  };
}
