import { command, computed, state } from "ccstate";
import { parsePatch } from "diff";
import { object, string } from "zod";
import {
  requestNodeFs$,
  type NodeTunnelOutcome,
} from "../node-tunnel-transport.ts";
import { resetSignal } from "../utils.ts";
import type { Reader } from "./project-git.ts";

export type ChangeKind = "staged" | "unstaged" | "untracked";
export interface FileChoice {
  readonly file: string;
  readonly kind: ChangeKind;
  readonly raw: boolean;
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
    snapshot$: Reader["snapshot$"];
    choice: FileChoice;
    request: Promise<NodeTunnelOutcome<unknown>>;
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
      snapshot$: reader.snapshot$,
      choice,
      request: set(requestNodeFs$, reader.folder.connectionId, path, signal),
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
    const result = await selected.request;
    if (result.kind !== "ok") {
      return null;
    }
    const { text } = textSchema.parse(result.value);
    return { text, hunks: selected.choice.raw ? [] : parseHunks(text) };
  });
  return { selection$, select$, detail$, owner };
}
