import type { FileDiff as DiffView, FileDiffMetadata } from "@pierre/diffs";
import { command, type Command } from "ccstate";
import type { Element, Root } from "hast";
import { isFilePatch } from "../lib/git-diff.ts";
import { theme$ } from "./theme.ts";
import { onRef, throwIfAbort } from "./utils.ts";

export interface PatchPreviewSignals {
  readonly patch: string;
  readonly panel: boolean;
  readonly containerRef$: Command<
    (() => void) | undefined,
    [HTMLDivElement | null]
  >;
}

// Declared here rather than in the parse pipeline: the pipeline emits only
// `data.patch`, and this field is written by the signals layer once `@pierre/diffs`
// and its Highlights highlighter have been prepared.
declare module "hast" {
  interface Data {
    patchSignals?: PatchPreviewSignals;
  }
}

const panelTheme = "okou-terminal";

function createDiffLoader() {
  let registered = false;
  return async (panel: boolean) => {
    const {
      DEFAULT_THEMES,
      FileDiff,
      preloadHighlighter,
      registerCustomCSSVariableTheme,
    } = await import("@pierre/diffs");
    // Every project preview inherits the current palette from its host.
    if (panel && !registered) {
      registerCustomCSSVariableTheme(panelTheme, {});
      registered = true;
    }
    await preloadHighlighter({
      themes: panel ? [panelTheme] : Object.values(DEFAULT_THEMES),
      langs: [],
      preferredHighlighter: "highlights",
    });
    return FileDiff;
  };
}
const loadDiffRenderer = createDiffLoader();

function createPatchPreviewSignals(
  patch: string,
  panel: boolean,
  FileDiff: typeof DiffView,
  files: readonly FileDiffMetadata[],
): PatchPreviewSignals {
  const containerRef$ = onRef(
    command(({ get }, host: HTMLDivElement, signal: AbortSignal) => {
      const views: DiffView[] = [];
      let activeTheme = get(theme$);
      for (const fileDiff of files) {
        const view = new FileDiff({
          preferredHighlighter: "highlights",
          diffStyle: "unified",
          diffIndicators: "classic",
          overflow: "wrap",
          lineDiffType: "word",
          hunkSeparators: "simple",
          disableFileHeader: panel && files.length === 1,
          ...(panel ? { theme: panelTheme } : {}),
          themeType: activeTheme,
        });
        views.push(view);
        view.render({ fileDiff, containerWrapper: host });
      }
      window.addEventListener(
        "okou-theme-change",
        () => {
          const nextTheme =
            document.documentElement.dataset.theme === "dark"
              ? "dark"
              : "light";
          if (nextTheme === activeTheme) {
            return;
          }
          activeTheme = nextTheme;
          for (const view of views) {
            view.setThemeType(nextTheme);
          }
        },
        { signal },
      );
      signal.addEventListener(
        "abort",
        () => {
          for (const view of views) {
            view.cleanUp();
          }
        },
        { once: true },
      );
    }),
  );
  return { patch, panel, containerRef$ };
}

async function parsePatch(patch: string) {
  const { parsePatchFiles } = await import("@pierre/diffs");
  return parsePatchFiles(patch, { throwOnError: true }).flatMap((entry) => {
    return entry.files;
  });
}

/**
 * Loads `@pierre/diffs`, warms its Highlights engine, and parses a full file
 * patch ahead of render. Returns `null` for incomplete, empty, binary, or
 * oversized patches so callers fall back to plain text without layout swaps.
 */
export async function preparePatchPreview(
  patch: string,
  { panel = false }: { readonly panel?: boolean } = {},
): Promise<PatchPreviewSignals | null> {
  // Bound the number of DOM rows even for a 512 KiB patch of blank lines.
  if (!isFilePatch(patch) || patch.split("\n", 5001).length > 5000) {
    return null;
  }
  // Start syntax loading and strict parsing independently. If either is
  // unavailable the original patch must remain readable.
  const [renderer, parsed] = await Promise.allSettled([
    loadDiffRenderer(panel),
    parsePatch(patch),
  ]);
  if (renderer.status === "rejected") {
    throwIfAbort(renderer.reason);
    return null;
  }
  if (parsed.status === "rejected") {
    throwIfAbort(parsed.reason);
    return null;
  }
  const files = parsed.value;
  if (
    !files.length ||
    files.some((file) => {
      return !file.hunks.length;
    })
  ) {
    return null;
  }
  return createPatchPreviewSignals(patch, panel, renderer.value, files);
}

export interface PatchPreviewRegistry {
  readonly prepare: (patch: string) => Promise<PatchPreviewSignals | null>;
}

/**
 * A per-surface cache of prepared patch previews. Deduplicates repeated patches
 * while the thread or document lives without holding a global cache.
 */
export function createPatchPreviewRegistry(): PatchPreviewRegistry {
  const preparedByPatch = new Map<
    string,
    Promise<PatchPreviewSignals | null>
  >();

  const prepare = (patch: string): Promise<PatchPreviewSignals | null> => {
    const existing = preparedByPatch.get(patch);
    if (existing !== undefined) {
      return existing;
    }
    const pending = preparePatchPreview(patch);
    preparedByPatch.set(patch, pending);
    return pending;
  };

  return { prepare };
}

/**
 * Prepares every `data.patch` marker in a parsed tree before the tree reaches
 * React. Trees without full file patches return immediately without loading
 * `@pierre/diffs`.
 */
export function embedPatchPreviews(
  tree: Root,
  resolve: (patch: string) => Promise<PatchPreviewSignals | null>,
): Promise<void> | undefined {
  const targets: { node: Element; patch: string }[] = [];
  const visitNode = (node: Root | Element): void => {
    for (const child of node.children) {
      if (child.type !== "element") {
        continue;
      }
      const patch = child.data?.patch;
      if (typeof patch === "string") {
        targets.push({ node: child, patch });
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
    await Promise.all(
      targets.map(async ({ node, patch }) => {
        const signals = await resolve(patch);
        if (signals !== null) {
          node.data = { ...node.data, patchSignals: signals };
        }
      }),
    );
  })();
}
