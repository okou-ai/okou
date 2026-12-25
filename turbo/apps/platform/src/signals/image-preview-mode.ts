import { command, computed } from "ccstate";
import { refreshWorkspaceLayout$ } from "./chat-page/workspace-layout.ts";
import { localStorageSignals } from "./external/local-storage.ts";
import type { ZoomableImageCanvasSignals } from "./zoomable-image-canvas.ts";

const mode = localStorageSignals("image-preview-mode");

export const imagePreviewFullscreen$ = computed((get) => {
  return get(mode.get$) === "fullscreen";
});

export const showImagesInSidebar$ = command(({ set }) => {
  set(mode.set$, "sidebar");
});

export const toggleImagePreviewFullscreen$ = command(
  async (
    { get, set },
    canvas: ZoomableImageCanvasSignals,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(canvas.reset$);
    if (get(imagePreviewFullscreen$)) {
      set(showImagesInSidebar$);
    } else {
      set(mode.set$, "fullscreen");
    }
    await set(refreshWorkspaceLayout$, signal);
  },
);
