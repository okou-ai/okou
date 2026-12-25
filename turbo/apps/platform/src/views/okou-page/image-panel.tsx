import { useClosePanel } from "./use-panel-actions.ts";
import { panelSurfaceClassName } from "@okouai/ui";
import { useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  imageGalleryRequest$,
  imagePanelCanvas,
  navigateGallery$,
  readImageOwner$,
  toggleImageFullscreen$,
  type ImagePanelState,
} from "../../signals/chat-page/image-panel.ts";
import { closeWorkspacePanel$ } from "../../signals/chat-page/panel-coordinator.ts";
import { emptyPreviewItem$ } from "../../signals/chat-page/chat-artifact-preview.ts";
import { ArtifactSidebarContent } from "./artifact-sidebar.tsx";
import { ThreadPanelHeader } from "./workspace-panel-header.tsx";

export function ImagePanel({ panel }: { readonly panel: ImagePanelState }) {
  const { t } = useTranslation();
  const close = useClosePanel(closeWorkspacePanel$);
  const toggle = useSet(toggleImageFullscreen$);
  const move = useSet(navigateGallery$);
  const { current, previous, next, threadId, fullscreen } = panel;
  const gallery = useLoadable(imageGalleryRequest$);
  const loading =
    gallery.state === "loading" ||
    (gallery.state === "hasData" && gallery.data === null);
  const detail = useLoadable(current?.artifactReads.item$ ?? emptyPreviewItem$);
  if (!current) {
    return (
      <aside className={panelSurfaceClassName} aria-busy={loading}>
        <ThreadPanelHeader
          title={t(($) => {
            return $.artifacts.sidebar.singularTitle;
          })}
          onClose={close}
        />
        {!loading && (
          <p className="m-auto text-sm text-muted-foreground">
            {t(($) => {
              return $.artifacts.sidebar.unavailable;
            })}
          </p>
        )}
      </aside>
    );
  }
  return (
    <ArtifactSidebarContent
      artifactRef={current}
      threadId={threadId}
      item={detail.state === "hasData" ? detail.data : undefined}
      actionsPending={detail.state === "loading"}
      readOwner$={readImageOwner$}
      imageCanvasSignals={imagePanelCanvas}
      imageNavigation={{
        onPrevious: previous
          ? () => {
              move("previous");
            }
          : undefined,
        onNext: next
          ? () => {
              move("next");
            }
          : undefined,
      }}
      fullscreenState={{ active: fullscreen, toggle }}
      deletionOrigin={{ kind: "image-panel" }}
      onClose={close}
    />
  );
}
