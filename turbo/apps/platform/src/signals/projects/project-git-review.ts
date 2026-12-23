import {
  searchParams$,
  replaceSearchParams$,
  historyState$,
  hash$,
} from "../route.ts";
import { pageSignal$ } from "../page-signal.ts";
import {
  gitReaders$,
  gitProjectId$,
  folderKey,
  type GitStatus,
  type Reader,
} from "./project-git.ts";
import { projects$ } from "./projects.ts";

import { command, computed, state } from "ccstate";
import { parsePatch } from "diff";
import { object, string } from "zod";
import { resetSignal } from "../utils.ts";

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

export const gitSelection$ = computed((get): FileChoice | null => {
  const params = get(searchParams$);
  const file = params.get("gitFile");
  const kind = params.get("gitKind");
  if (
    !file ||
    (kind !== "unstaged" && kind !== "staged" && kind !== "untracked")
  ) {
    return null;
  }
  return { file, kind, raw: params.get("gitView") === "file" };
});

// The command owns cancellation. Only a rendered detail reads the file.
const resetFile$ = resetSignal();
type ReadFile = (reader: Reader, path: string) => Promise<unknown>;
const readFile$ = state<ReadFile | null>(null);
export const syncGitDetail$ = command(({ get, set }) => {
  if (get(searchParams$).get("panel") !== "git" || !get(gitSelection$)) {
    set(resetFile$);
    set(readFile$, null);
    return;
  }
  const signal = set(resetFile$, get(pageSignal$));
  set(readFile$, () => {
    return (reader: Reader, path: string) => {
      return reader.fileRequest(path, signal);
    };
  });
});

export const selectGitFile$ = command(({ get, set }, choice: FileChoice) => {
  const params = new URLSearchParams(get(searchParams$));
  params.set("gitFile", choice.file);
  params.set("gitKind", choice.kind);
  params.set("gitView", choice.raw ? "file" : "diff");
  set(replaceSearchParams$, params, get(historyState$), get(hash$));
  set(syncGitDetail$);
});
const reader$ = computed((get) => {
  const id = get(gitProjectId$);
  const project = get(projects$).find((p) => {
    return p.id === id;
  });
  return project?.connectionId && project.path
    ? get(gitReaders$).get(folderKey(project))
    : undefined;
});
export const gitDetail$ = computed(async (get) => {
  const reader = get(reader$);
  const choice = get(gitSelection$);
  const read = get(readFile$);
  if (!reader || !choice || !read) {
    return null;
  }
  const status = await get(reader.status$);
  if (typeof status === "string" || !hasChange(status, choice)) {
    return null;
  }
  const query = new URLSearchParams({
    path: reader.folder.path,
    file: choice.file,
    kind: choice.kind,
  });
  const path =
    "/v1/fs/git/" + (choice.raw ? "file" : "diff") + "?" + query.toString();
  const result = await read(reader, path);
  if (result === null) {
    return null;
  }
  const { text } = textSchema.parse(result);
  return { text, hunks: choice.raw ? [] : parseHunks(text) };
});
