import { panelSearchParams$, replacePanelParams$ } from "../route.ts";

import { fetchNodeJson } from "../node-tunnel-transport.ts";
import {
  gitPanelReader$,
  type GitStatus,
  type PanelTunnel,
} from "./project-git.ts";

import { command, computed, state } from "ccstate";
import { createCodeBlockTree } from "../../lib/markdown/pipeline.ts";
import { preparePatchPreview } from "../patch-preview.ts";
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

// The command owns cancellation. Only a rendered detail reads the file.
const resetFile$ = resetSignal();
function selectedFile(choice: FileChoice, signal: AbortSignal) {
  return {
    choice,
    async load(tunnel: PanelTunnel, folder: string) {
      signal.throwIfAborted();
      await tunnel.ensureFresh();
      signal.throwIfAborted();
      const query = new URLSearchParams({
        path: folder,
        file: choice.file,
        kind: choice.kind,
      });
      const path =
        "/v1/fs/git/" + (choice.raw ? "file" : "diff") + "?" + query.toString();
      const response = await fetchNodeJson(tunnel.session, path, signal);
      signal.throwIfAborted();
      return response.status === 200 ? response.body : null;
    },
  };
}
const selected$ = state<ReturnType<typeof selectedFile> | null>(null);
export const syncGitDetail$ = command(({ get, set }, parent: AbortSignal) => {
  const choice = get(gitSelection$);
  if (get(panelSearchParams$).get("pnl_type") !== "local" || !choice) {
    set(resetFile$);
    set(selected$, null);
    return;
  }
  const signal = set(resetFile$, parent);
  set(selected$, selectedFile(choice, signal));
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
  const selection = get(selected$);
  if (!reader || !selection) {
    return null;
  }
  const { choice } = selection;
  const status = await get(reader.status$);
  const tunnel = get(reader.tunnel$);
  if (typeof status === "string" || !hasChange(status, choice) || !tunnel) {
    return null;
  }
  const result = await selection.load(tunnel, reader.folder.path);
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
