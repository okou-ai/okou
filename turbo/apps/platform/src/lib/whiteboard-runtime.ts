import type { ExcalidrawElement } from "@excalidraw/excalidraw/element/types";
import type { AppState, BinaryFiles } from "@excalidraw/excalidraw/types";
import type { ComponentType } from "react";

declare global {
  interface Window {
    EXCALIDRAW_ASSET_PATH?: string | string[];
  }
}

/** Scene data only: no editor UI state, collaborators, or DOM references. */
export interface WhiteboardScene {
  readonly elements: readonly ExcalidrawElement[];
  readonly appState: Pick<
    AppState,
    "scrollX" | "scrollY" | "zoom" | "viewBackgroundColor"
  >;
  readonly files: BinaryFiles;
}

export interface WhiteboardEditorProps {
  readonly initialScene: WhiteboardScene | null;
  readonly onChange: (scene: WhiteboardScene) => void;
  readonly onReady: (exportPng: () => Promise<Blob>) => void;
  readonly theme?: "light" | "dark";
}

/** The caller owns loading, errors, and the lifetime of the mounted editor. */
export async function loadWhiteboardEditor(): Promise<{
  default: ComponentType<WhiteboardEditorProps>;
}> {
  const assetPath = new URL(import.meta.env.BASE_URL, window.location.href)
    .pathname;
  window.EXCALIDRAW_ASSET_PATH = new URL(
    "assets/whiteboard-assets-v0.18.1/",
    new URL(assetPath, window.location.origin),
  ).href;
  return await import("../views/okou-page/whiteboard-editor.tsx");
}
