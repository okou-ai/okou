import { command, computed } from "ccstate";
import { refreshWorkspaceLayout$ } from "./chat-page/workspace-layout.ts";
import { localStorageSignals } from "./external/local-storage.ts";

// Fullscreen belongs to the current viewer, independently of its host.
const mode = localStorageSignals("image-preview-mode");

export const imagePreviewDialog$ = computed((get) => {
  return get(mode.get$) === "dialog";
});

export const showImagesInSidebar$ = command(({ set }) => {
  set(mode.set$, "sidebar");
});

export const toggleImagePreviewMode$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (get(imagePreviewDialog$)) {
      set(showImagesInSidebar$);
    } else {
      set(mode.set$, "dialog");
    }
    await set(refreshWorkspaceLayout$, signal);
  },
);
