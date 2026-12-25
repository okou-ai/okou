import { computed, type Computed } from "ccstate";
import type { Root } from "hast";
import { visit } from "unist-util-visit";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { authenticatedWebFile } from "../lib/message-url.ts";
import { createPlainMarkdownTree } from "../lib/markdown/plain-markdown.ts";
import { parseMarkdownTree } from "../lib/markdown/pipeline.ts";
import { embedMarkdownHtmlPreviews } from "./markdown-html-preview.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import {
  createMermaidDiagramRegistry,
  embedMermaidSignals,
  hasMermaidNodes,
  mermaidRuntime$,
  type MermaidDiagramPreviewCommand,
} from "./mermaid-diagram.ts";
import {
  createPatchPreviewRegistry,
  embedPatchPreviews,
} from "./patch-preview.ts";
import type { TextPreviewComputed } from "./text-preview.ts";
import {
  createAttachmentPreviewSignals,
  type AttachmentPreviewSignals,
} from "./attachment-resource-url.ts";

declare module "hast" {
  interface Data {
    /** The authorized resource for an image embedded in a Markdown document. */
    markdownImagePreview?: AttachmentPreviewSignals;
  }
}

export type MarkdownPreviewTreeComputed = Computed<Promise<Root>>;

/** Derive one preview tree and its diagram graph from the current text. */
export function createMarkdownPreviewTree(
  text$: TextPreviewComputed,
  openDiagram$: MermaidDiagramPreviewCommand,
  threadId?: string,
  options: {
    readonly baseUrl?: string | Computed<Promise<string>>;
  } = {},
): MarkdownPreviewTreeComputed {
  return computed(async (get): Promise<Root> => {
    const { text: source } = await get(text$);
    const plainTree = createPlainMarkdownTree(source, { mathEnabled: true });
    if (plainTree !== null) {
      return plainTree;
    }
    const features = await get(featureSwitches$);
    const tree = parseMarkdownTree(source, {
      math: true,
      mermaid: true,
      tableExportThreadId: threadId,
      htmlPreview: features[FeatureSwitchKey.MarkdownHtmlPreview] && "report",
    });
    const baseUrl =
      typeof options.baseUrl === "string"
        ? options.baseUrl
        : options.baseUrl
          ? await get(options.baseUrl)
          : location.href;
    embedMarkdownHtmlPreviews(tree, baseUrl);
    const diagrams = createMermaidDiagramRegistry(openDiagram$, {
      showSource: true,
    });
    const mermaidRuntime = hasMermaidNodes(tree)
      ? get(mermaidRuntime$)
      : undefined;
    const patches = createPatchPreviewRegistry();
    await Promise.all([
      mermaidRuntime
        ? embedMermaidSignals(tree, (code) => {
            return diagrams.prepare(code, mermaidRuntime);
          })
        : undefined,
      embedPatchPreviews(tree, patches.prepare),
    ]);
    const images = new Map<string, AttachmentPreviewSignals>();
    visit(tree, "element", (node) => {
      const source = node.tagName === "img" ? node.properties.src : undefined;
      if (
        typeof source !== "string" ||
        (!parseArtifactReference(source, location.origin) &&
          !authenticatedWebFile(source))
      ) {
        return;
      }
      const preview =
        images.get(source) ?? createAttachmentPreviewSignals(source);
      images.set(source, preview);
      node.data = { ...node.data, markdownImagePreview: preview };
    });
    return tree;
  });
}
