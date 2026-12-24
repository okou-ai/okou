import type { FileDiff as DiffView } from "@pierre/diffs";
import { command } from "ccstate";
import { isFilePatch } from "../lib/git-diff.ts";
import { theme$ } from "./theme.ts";
import { onRef } from "./utils.ts";

async function preparePatch(patch: string) {
  const { FileDiff, parsePatchFiles } = await import("@pierre/diffs");
  const files = parsePatchFiles(patch, { throwOnError: true }).flatMap(
    (entry) => {
      return entry.files;
    },
  );
  return { FileDiff, files };
}

// Enhance the literal patch only while its host is mounted. Markdown can
// contain incomplete patches and Git can return binary or mode-only changes.
export const mountPatchPreview$ = onRef(
  command(async ({ get }, root: HTMLDivElement, signal: AbortSignal) => {
    const source = root.querySelector("pre");
    const host = root.querySelector<HTMLElement>("[data-patch-view]");
    if (!source || !host) {
      return;
    }
    const patch = source.textContent;
    // Bound the number of DOM rows even for a 512 KiB patch of blank lines.
    if (!isFilePatch(patch) || patch.split("\n", 5001).length > 5000) {
      return;
    }
    const [result] = await Promise.allSettled([preparePatch(patch)]);
    if (signal.aborted) {
      return;
    }
    if (result.status === "rejected") {
      // Incomplete hunks must stay readable without repairing their counts.
      return;
    }
    const { FileDiff, files } = result.value;
    if (
      !files.length ||
      files.some((file) => {
        return !file.hunks.length;
      })
    ) {
      return;
    }
    const views: DiffView[] = [];
    signal.addEventListener("abort", () => {
      for (const view of views) {
        view.cleanUp();
      }
      source.hidden = false;
    });
    for (const fileDiff of files) {
      const view = new FileDiff({
        preferredHighlighter: "highlights",
        diffStyle: "unified",
        diffIndicators: "classic",
        overflow: "wrap",
        lineDiffType: "word",
        hunkSeparators: "simple",
        disableFileHeader: root.dataset.panel === "true" && files.length === 1,
        themeType: get(theme$),
      });
      views.push(view);
      view.render({ fileDiff, containerWrapper: host });
    }
    source.hidden = true;
  }),
);
