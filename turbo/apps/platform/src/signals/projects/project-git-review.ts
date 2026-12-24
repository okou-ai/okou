import { panelSearchParams$, replacePanelParams$ } from "../route.ts";

import {
  explicitLocalTab$,
  gitPanelReader$,
  type GitStatus,
  type Reader,
} from "./project-git.ts";

import { command, computed, state } from "ccstate";
import { createCodeBlockTree } from "../../lib/markdown/pipeline.ts";
import { preparePatchPreview } from "../patch-preview.ts";
import { object, string } from "zod";
import { createDemandReader, resetSignal } from "../utils.ts";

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
export const gitSelection$ = computed((get): FileChoice | null => {
  const params = get(panelSearchParams$);
  const file = params.get("pnl_gitFile");
  const kind = params.get("pnl_gitKind");
  if (
    !file ||
    (kind !== "unstaged" && kind !== "staged" && kind !== "untracked")
  ) {
    return null;
  }
  return { file, kind, raw: params.get("pnl_gitView") === "file" };
});

export const hasGitSelection$ = computed((get) => {
  return get(gitSelection$) !== null;
});

// The command owns cancellation. Only a rendered detail reads the file.
const resetFile$ = resetSignal();
const openFileReader$ = createDemandReader(
  async ({ reader, path }: { reader: Reader; path: string }, signal) => {
    return await reader.fileRequest(path, signal);
  },
);
const readFile$ = state<ReturnType<typeof openFileReader$.write> | null>(null);
export const syncGitDetail$ = command(({ get, set }, parent: AbortSignal) => {
  if (
    get(panelSearchParams$).get("pnl_type") !== "local" ||
    get(explicitLocalTab$) === "agents" ||
    !get(gitSelection$)
  ) {
    set(resetFile$);
    set(readFile$, null);
    return;
  }
  const signal = set(resetFile$, parent);
  set(readFile$, set(openFileReader$, signal));
});

export const selectGitFile$ = command(
  ({ get, set }, choice: FileChoice | null) => {
    const params = new URLSearchParams(get(panelSearchParams$));
    if (!choice) {
      params.delete("pnl_gitFile");
      params.delete("pnl_gitKind");
      params.delete("pnl_gitView");
      set(replacePanelParams$, params);
      return;
    }
    params.set("pnl_gitFile", choice.file);
    params.set("pnl_gitKind", choice.kind);
    params.set("pnl_gitView", choice.raw ? "file" : "diff");
    set(replacePanelParams$, params);
  },
);
export const gitDetail$ = computed(async (get) => {
  const reader = get(gitPanelReader$);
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
  const result = await read.request({ reader, path });
  if (result === null) {
    return null;
  }
  const { text } = textSchema.parse(result);
  if (!choice.raw) {
    const patch = await preparePatchPreview(text, { panel: true });
    return { diff: text, patch };
  }
  const language = /\.([a-z0-9_+-]+)$/iu.exec(choice.file)?.[1];
  return { tree: text ? createCodeBlockTree(text, language) : null };
});
