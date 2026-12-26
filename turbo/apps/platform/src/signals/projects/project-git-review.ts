import { panelSearchParams$, replacePanelParams$ } from "../route.ts";

import { readNodeFs$, type NodeFsTunnel } from "../node-tunnel-transport.ts";
import type { GitStatus } from "./project-git.ts";
import { command, computed } from "ccstate";
import { createCodeBlockTree } from "../../lib/markdown/pipeline.ts";
import { preparePatchPreview } from "../patch-preview.ts";
import { object, string } from "zod";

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

export const loadGitDetail$ = command(
  async (
    { set },
    tunnel: NodeFsTunnel,
    folder: string,
    choice: FileChoice,
    signal: AbortSignal,
  ) => {
    const query = new URLSearchParams({
      path: folder,
      file: choice.file,
      kind: choice.kind,
    });
    const path =
      "/v1/fs/git/" + (choice.raw ? "file" : "diff") + "?" + query.toString();
    const response = await set(readNodeFs$, tunnel, path, signal);
    signal.throwIfAborted();
    if (response.kind !== "ok") {
      return null;
    }
    const parsed = textSchema.safeParse(response.value);
    if (!parsed.success) {
      return null;
    }
    const { text } = parsed.data;
    if (!choice.raw) {
      const patch = await preparePatchPreview(text, { panel: true });
      signal.throwIfAborted();
      return { diff: text, patch };
    }
    const language = /\.([a-z0-9_+-]+)$/iu.exec(choice.file)?.[1];
    return { tree: text ? createCodeBlockTree(text, language) : null };
  },
);
