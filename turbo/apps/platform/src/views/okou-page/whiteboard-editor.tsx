import { Excalidraw, exportToBlob } from "@excalidraw/excalidraw";
import "@excalidraw/excalidraw/index.css";
import type { ExcalidrawImperativeAPI } from "@excalidraw/excalidraw/types";
import type { WhiteboardEditorProps } from "../../lib/whiteboard-runtime.ts";

/** The official editor owns drawing interaction; the caller owns scene storage. */
function WhiteboardEditor({
  initialScene,
  onChange,
  onReady,
  theme = "light",
}: WhiteboardEditorProps) {
  const registerApi = (api: ExcalidrawImperativeAPI) => {
    onReady(async () => {
      const appState = api.getAppState();
      return await exportToBlob({
        // This API returns every nondeleted element, not only the viewport.
        elements: api.getSceneElements(),
        files: api.getFiles(),
        mimeType: "image/png",
        appState: {
          ...appState,
          viewBackgroundColor:
            appState.viewBackgroundColor === "transparent"
              ? "#ffffff"
              : appState.viewBackgroundColor,
          exportBackground: true,
          exportEmbedScene: false,
          exportWithDarkMode: false,
        },
      });
    });
  };

  return (
    <Excalidraw
      initialData={
        initialScene ?? { appState: { viewBackgroundColor: "#ffffff" } }
      }
      onChange={(elements, appState, files) => {
        onChange({
          elements,
          appState: {
            scrollX: appState.scrollX,
            scrollY: appState.scrollY,
            zoom: { value: appState.zoom.value },
            viewBackgroundColor: appState.viewBackgroundColor,
          },
          files,
        });
      }}
      excalidrawAPI={registerApi}
      theme={theme}
      handleKeyboardGlobally={false}
      aiEnabled={false}
      validateEmbeddable={false}
      UIOptions={{
        canvasActions: {
          export: false,
          loadScene: false,
          saveToActiveFile: false,
          saveAsImage: false,
          toggleTheme: false,
        },
      }}
    />
  );
}

export default WhiteboardEditor;
