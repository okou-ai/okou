import { pageSignal$ } from "../page-signal.ts";
import { command, computed, state } from "ccstate";
import { localStorageSignals } from "../external/local-storage.ts";
import {
  bindWorkspaceResize,
  createResizeMask,
} from "../okou-page/unified-chat-workspace.ts";
import { resetSignal } from "../utils.ts";

export const MIN_SPLIT = 15;
export const MAX_SPLIT = 80;
const stored = localStorageSignals("project-git-list-percent");
const live$ = state<number | null>(null);
const drag$ = resetSignal();
function clamp(value: number) {
  return Math.min(MAX_SPLIT, Math.max(MIN_SPLIT, Math.round(value)));
}
export const gitSplit$ = computed((get) => {
  return get(live$) ?? clamp(Number(get(stored.get$)) || 38);
});
export const keyGitSplit$ = command(({ get, set }, key: string) => {
  const value = get(gitSplit$);
  const next = new Map([
    ["ArrowUp", value - 5],
    ["ArrowDown", value + 5],
    ["Home", MIN_SPLIT],
    ["End", MAX_SPLIT],
  ]).get(key);
  if (next === undefined) {
    return false;
  }
  set(stored.set$, String(clamp(next)));
  return true;
});
export const resizeGitSplit$ = command(
  ({ get, set }, handle: HTMLDivElement, pointerId: number) => {
    const bounds = handle.parentElement?.getBoundingClientRect();
    if (!bounds?.height) {
      return;
    }
    const signal = set(drag$, get(pageSignal$));
    const mask = createResizeMask("data-git-split-mask");
    mask.style.cursor = "row-resize";
    handle.setPointerCapture(pointerId);
    bindWorkspaceResize(
      {
        handle,
        pointerId,
        mask,
        axis: "y",
        onMove(y) {
          set(live$, clamp((100 * (y - bounds.top)) / bounds.height));
        },
        finish() {
          set(stored.set$, String(get(gitSplit$)));
          set(drag$);
        },
        onAbort() {
          set(live$, null);
        },
      },
      signal,
    );
  },
);
