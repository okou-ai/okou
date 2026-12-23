import { command, computed, state } from "ccstate";
import { parsePatch } from "diff";
import { object, string } from "zod";
import { resetSignal } from "../utils.ts";
import type { GitStatus, Reader } from "./project-git.ts";

export type ChangeKind = "staged" | "unstaged" | "untracked";
export interface FileChoice {
  readonly file: string;
  readonly kind: ChangeKind;
  readonly raw: boolean;
}
export function hasChange(status: GitStatus, choice: FileChoice) {
  return status[choice.kind].some((file) => {
    return file.path === choice.file;
  });
}
export interface GitTarget {
  readonly type: "project-git";
  readonly projectId: string;
  readonly review: ReturnType<typeof createGitReview>;
}

const textSchema = object({ text: string() });
function parseHunks(text: string) {
  // Avoid creating thousands of DOM nodes for a single large patch.
  if (text.split("\n", 5001).length > 5000) {
    return [];
  }
  return parsePatch(text).flatMap((patch) => {
    return patch.hunks;
  });
}
export type GitHunks = ReturnType<typeof parseHunks>;

// A selection belongs to this sidebar session, never to its shared status.
export function createGitReview(owner: AbortSignal) {
  const selected$ = state<{
    status$: Reader["status$"];
    choice: FileChoice;
    read: () => Promise<unknown>;
  } | null>(null);
  const replace$ = resetSignal();
  const select$ = command(({ set }, reader: Reader, choice: FileChoice) => {
    const signal = set(replace$, owner);
    const query = new URLSearchParams({
      path: reader.folder.path,
      file: choice.file,
      kind: choice.kind,
    });
    const path =
      "/v1/fs/git/" + (choice.raw ? "file" : "diff") + "?" + query.toString();
    set(selected$, {
      status$: reader.status$,
      choice,
      read: reader.fileRequest(path, signal),
    });
  });
  const selection$ = computed((get) => {
    return get(selected$);
  });
  const detail$ = computed(async (get) => {
    const selected = get(selected$);
    if (!selected) {
      return null;
    }
    const status = await get(selected.status$);
    if (typeof status === "string" || !hasChange(status, selected.choice)) {
      return null;
    }
    const result = await selected.read();
    if (result === null) {
      return null;
    }
    const { text } = textSchema.parse(result);
    return { text, hunks: selected.choice.raw ? [] : parseHunks(text) };
  });
  return { selection$, select$, detail$, owner };
}
