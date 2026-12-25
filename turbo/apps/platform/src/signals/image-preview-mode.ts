import { command, computed } from "ccstate";
import { imagePreviewModeEnabled$ } from "./external/feature-switch.ts";
import { localStorageSignals } from "./external/local-storage.ts";

// Fullscreen belongs to the current viewer, independently of its host.
export type ImagePreviewMode = "dialog" | "sidebar";
const mode = localStorageSignals("image-preview-mode");

export const imagePreviewMode$ = computed((get) => {
  if (!get(imagePreviewModeEnabled$)) {
    return null;
  }
  return get(mode.get$) === "sidebar" ? "sidebar" : "dialog";
});

export const setImagePreviewMode$ = command(
  ({ get, set }, choice: ImagePreviewMode) => {
    if (get(imagePreviewModeEnabled$)) {
      set(mode.set$, choice);
    }
  },
);
