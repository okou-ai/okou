import { command, computed } from "ccstate";
import { refreshWorkspaceLayout$ } from "./chat-page/workspace-layout.ts";
import { imagePreviewModeEnabled$ } from "./external/feature-switch.ts";
import { localStorageSignals } from "./external/local-storage.ts";

// Fullscreen belongs to the current viewer, independently of its host.
const mode = localStorageSignals("image-preview-mode");

export const imagePreviewMode$ = computed((get) => {
  if (!get(imagePreviewModeEnabled$)) {
    return null;
  }
  return get(mode.get$) === "dialog" ? "dialog" : "sidebar";
});

export const showImagesInSidebar$ = command(({ get, set }) => {
  if (get(imagePreviewModeEnabled$)) {
    set(mode.set$, "sidebar");
  }
});

export const toggleImagePreviewMode$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const current = get(imagePreviewMode$);
    if (!current) {
      return;
    }
    set(mode.set$, current === "dialog" ? "sidebar" : "dialog");
    await set(refreshWorkspaceLayout$, signal);
  },
);
