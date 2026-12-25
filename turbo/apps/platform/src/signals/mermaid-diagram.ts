import type { MermaidLiteApi } from "@okouai/mermaid-lite";
import { command, computed, type Command } from "ccstate";
import type { Element, Root } from "hast";
import {
  loadMermaidRuntime,
  renderMermaidDiagramFile,
} from "../lib/mermaid-renderer.ts";

import { createObjectUrlResource } from "./object-url-resource.ts";
import { onRef, throwIfAbort } from "./utils.ts";

// Share dynamic import and one-time initialization across diagram surfaces
// until the page is reloaded.
export const mermaidRuntime$ = computed(loadMermaidRuntime);

/** Returns true when a parsed tree contains at least one Mermaid diagram node. */
export function hasMermaidNodes(tree: Root): boolean {
  const visitNode = (node: Root | Element): boolean => {
    for (const child of node.children) {
      if (child.type !== "element") {
        continue;
      }
      if (child.data?.mermaid !== undefined || visitNode(child)) {
        return true;
      }
    }
    return false;
  };
  return visitNode(tree);
}

/**
 * A black-on-white SVG layout, independent of the app theme. Each mounted
 * image owns its own object URL.
 */
export interface MermaidDiagramImage {
  readonly file: File;
  readonly imageRef$: Command<
    (() => void) | undefined,
    [HTMLImageElement | null]
  >;
}

export interface MermaidDiagramSignals {
  readonly code: string;
  readonly showSource: boolean;
  /** `null` when the source is not a supported Mermaid diagram. */
  readonly image: MermaidDiagramImage | null;
  /**
   * Where this surface presents an expanded diagram. Required, because a
   * surface that renders Markdown outside the app shell has no viewer of its
   * own to fall back on: an omitted destination is a button that does nothing.
   */
  readonly openPreview$: MermaidDiagramPreviewCommand;
}

/** Opens one rendered diagram, owned by the caller's page lifetime. */
export type MermaidDiagramPreviewCommand = Command<
  void,
  [file: File, trigger: HTMLElement, signal: AbortSignal]
>;

// Declared here rather than in the parse pipeline: the pipeline emits only
// `data.mermaid` ({code}), and this field is written by the signals layer
// once the diagram SVG has been prepared.
declare module "hast" {
  interface Data {
    mermaidSignals?: MermaidDiagramSignals;
  }
}

/** Constructed before any mounted image needs a URL. */
function createDiagramImage(file: File): MermaidDiagramImage {
  const imageRef$ = onRef(
    command((_, element: HTMLImageElement, signal: AbortSignal) => {
      // A short URL keeps the SVG markup out of the image's src attribute.
      element.src = createObjectUrlResource(file, signal).url;
    }),
  );
  return { file, imageRef$ };
}

interface PendingDiagram extends Omit<MermaidDiagramSignals, "image"> {
  readonly image: Promise<MermaidDiagramImage | null>;
}

export interface MermaidDiagramRegistry {
  /** Prepare once per source and cache the rendered image for this surface. */
  readonly prepare: (
    code: string,
    mermaidRuntime: Promise<MermaidLiteApi>,
  ) => PendingDiagram;
}

/**
 * A registry scoped to one surface. Rendered diagrams live with this graph;
 * there is no application-wide source cache. Each mounted image owns a
 * separate URL and releases it on ref cleanup. The surface states where an
 * expanded diagram opens, since that differs between the app shell and a
 * public page.
 */
export function createMermaidDiagramRegistry(
  openPreview$: MermaidDiagramPreviewCommand,
  { showSource = false } = {},
): MermaidDiagramRegistry {
  const imageByCode = new Map<string, Promise<MermaidDiagramImage | null>>();

  const loadImage = (
    code: string,
    mermaidRuntime: Promise<MermaidLiteApi>,
  ): Promise<MermaidDiagramImage | null> => {
    const existing = imageByCode.get(code);
    if (existing !== undefined) {
      return existing;
    }
    const pending = (async (): Promise<MermaidDiagramImage | null> => {
      const mermaid = await mermaidRuntime;
      const file = await renderMermaidDiagramFile(code, mermaid);
      return file === null ? null : createDiagramImage(file);
    })();
    imageByCode.set(code, pending);
    return pending;
  };

  const prepare = (
    code: string,
    mermaidRuntime: Promise<MermaidLiteApi>,
  ): PendingDiagram => {
    return {
      code,
      image: loadImage(code, mermaidRuntime),
      openPreview$,
      showSource,
    };
  };

  return { prepare };
}

/**
 * Prepares every mermaid marker in a parsed tree ahead of render and embeds
 * its resolved signals on the node. Trees without mermaid fences return
 * immediately.
 */
export function embedMermaidSignals(
  tree: Root,
  resolve: (code: string, index: number) => PendingDiagram,
): Promise<void> | undefined {
  const targets: { node: Element; code: string; index: number }[] = [];
  const visitNode = (node: Root | Element): void => {
    for (const child of node.children) {
      if (child.type !== "element") {
        continue;
      }
      const mermaid = child.data?.mermaid;
      if (mermaid !== undefined) {
        targets.push({
          node: child,
          code: mermaid.code,
          index: targets.length,
        });
        continue;
      }
      visitNode(child);
    }
  };
  visitNode(tree);
  if (targets.length === 0) {
    return undefined;
  }
  return (async (): Promise<void> => {
    const diagrams = targets.map(({ code, index }) => {
      return resolve(code, index);
    });
    // Layout failures are independent across fences. Preserve each failed
    // fence as copyable source and keep successful diagrams expandable.
    const images = await Promise.allSettled(
      diagrams.map((diagram) => {
        return diagram.image;
      }),
    );
    for (const { node, index } of targets) {
      const result = images[index]!;
      if (result.status === "rejected") {
        throwIfAbort(result.reason);
      }
      const image = result.status === "fulfilled" ? result.value : null;
      node.data = {
        ...node.data,
        mermaidSignals: { ...diagrams[index]!, image },
      };
    }
  })();
}
