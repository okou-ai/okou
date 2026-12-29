import { SidebarFullscreenAction } from "../okou-page/sidebar-fullscreen-action.tsx";
import { ArtifactWindowAction } from "../okou-page/artifact-window-action.tsx";
import { ArtifactDiagramLightbox } from "./artifact-diagram-lightbox.tsx";
import {
  PanelActions,
  PanelControls,
  PanelSeparator,
  PanelClose,
  PanelHeader,
  PanelHeading,
  PanelTitle,
  PanelSubtitle,
  PreserveScrollAnchor,
  PanelAction,
  Dialog,
  DialogBody,
  DialogContent,
  DialogTitle,
} from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Download, Loader2, Share2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import type {
  PublicArtifactPreview,
  PublicArtifactPreviewSignals,
} from "../../signals/public-artifact-preview.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ArtifactPreviewBody } from "../okou-page/attachment-chips.tsx";
import {
  artifactFallbackSubtitle,
  artifactSupportsFullscreen,
} from "../okou-page/artifact-display.ts";

/** Public-page dialog, with no owner sharing, editing, or Drive actions. */
export function PublicArtifactLightbox({
  signals,
}: {
  readonly signals: PublicArtifactPreviewSignals;
}) {
  const current = useGet(signals.current$);
  return current ? (
    <PublicArtifactDialog signals={signals} current={current} />
  ) : (
    <ArtifactDiagramLightbox signals={signals.diagram} />
  );
}

function PublicArtifactDialog({
  signals,
  current,
}: {
  readonly signals: PublicArtifactPreviewSignals;
  readonly current: PublicArtifactPreview;
}) {
  const { t } = useTranslation();
  const visible = useGet(signals.visible$);
  const fullscreen = useGet(signals.fullscreen$);
  const close = useSet(signals.close$);
  const finishClose = useSet(signals.finishClose$);
  const toggleFullscreen = useSet(signals.toggleFullscreen$);
  const [downloadState, download] = useLoadableSet(signals.download$);
  let downloadMessage: string | undefined;
  if (downloadState.state === "hasError") {
    downloadMessage = t(($) => {
      return $.artifacts.toasts.downloadFailed;
    });
  } else if (
    downloadState.state === "hasData" &&
    downloadState.data?.kind === "unavailable"
  ) {
    downloadMessage = t(($) => {
      return $.artifacts.toasts.attachmentUnavailable;
    });
  }
  const resource = useLoadable(current.preview.resourceUrl$);
  const pageSignal = useGet(pageSignal$);
  return (
    <Dialog
      open={visible}
      onOpenChangeComplete={finishClose}
      onOpenChange={(open, details) => {
        if (!open && fullscreen && details.reason === "escape-key") {
          details.cancel();
          toggleFullscreen();
        } else if (!open) {
          close();
        }
      }}
    >
      <DialogContent
        showCloseButton={false}
        maxWidth={1440}
        height={1000}
        surface="canvas"
        mode={fullscreen ? "fullscreen" : "windowed"}
        overlayClassName="[@media(display-mode:standalone)]:-bottom-safe bg-gray-900/45 dark:bg-gray-900/45"
        contentClassName="flex flex-col gap-0 overflow-hidden bg-background p-0"
        data-testid="public-artifact-lightbox"
      >
        <PreserveScrollAnchor
          layoutKey={fullscreen}
          anchor={
            current.preview.kind === "markdown"
              ? {
                  viewportSelector: '[data-testid="artifact-dialog-stage"]',
                  anchorSelector: "h1, h2, h3, h4, h5, h6, p, pre, li, tr",
                }
              : undefined
          }
        >
          <PanelHeader>
            <PanelHeading>
              <PanelTitle render={<DialogTitle />}>{current.title}</PanelTitle>
              <PanelSubtitle role={downloadMessage ? "alert" : undefined}>
                {downloadMessage ??
                  artifactFallbackSubtitle(current.preview.kind, current.title)}
              </PanelSubtitle>
            </PanelHeading>
            <PublicArtifactActions
              url={current.preview.url}
              signals={signals}
              supportsFullscreen={artifactSupportsFullscreen(
                current.preview.kind,
              )}
              downloading={downloadState.state === "loading"}
              downloadAvailable={
                resource.state === "hasData" && !!resource.data
              }
              onDownload={() => {
                detach(download(pageSignal), Reason.DomCallback);
              }}
            />
          </PanelHeader>
          <DialogBody
            scrollable={false}
            className="overflow-hidden bg-background"
          >
            <ArtifactPreviewBody
              artifact={undefined}
              focusHtmlOnMount={false}
              fullscreen={fullscreen}
              imageCanvasSignals={signals.imageCanvas}
              preview={current.preview}
            />
          </DialogBody>
        </PreserveScrollAnchor>
      </DialogContent>
      <ArtifactDiagramLightbox signals={signals.diagram} />
    </Dialog>
  );
}

function PublicArtifactActions({
  url,
  signals,
  downloading,
  downloadAvailable,
  supportsFullscreen,
  onDownload,
}: {
  readonly signals: PublicArtifactPreviewSignals;
  readonly url: string;
  readonly downloading: boolean;
  readonly downloadAvailable: boolean;
  readonly supportsFullscreen: boolean;
  readonly onDownload: () => void;
}) {
  const { t } = useTranslation();
  const fullscreen = useGet(signals.fullscreen$);
  const close = useSet(signals.close$);
  const toggleFullscreen = useSet(signals.toggleFullscreen$);
  const copyLink = useSet(signals.copyLink$);
  const pageSignal = useGet(pageSignal$);
  return (
    <>
      <PanelActions>
        <PanelAction
          aria-label={t(($) => {
            return $.artifacts.sharing.copyLink;
          })}
          onClick={() => {
            detach(copyLink(pageSignal), Reason.DomCallback);
          }}
        >
          <Share2 size={18} />
        </PanelAction>
        <PanelAction
          disabled={downloading || !downloadAvailable}
          aria-label={t(($) => {
            return $.artifacts.actions.download;
          })}
          onClick={onDownload}
        >
          {downloading ? (
            <Loader2 size={18} className="animate-spin" />
          ) : (
            <Download size={18} />
          )}
        </PanelAction>
        <PanelSeparator />
      </PanelActions>
      <PanelControls
        fullscreen={
          supportsFullscreen && (
            <SidebarFullscreenAction
              alwaysVisible
              fullscreen={fullscreen}
              onToggleFullscreen={toggleFullscreen}
            />
          )
        }
        openWindow={downloadAvailable && <ArtifactWindowAction url={url} />}
        close={
          <PanelClose
            aria-label={t(($) => {
              return $.artifacts.actions.close;
            })}
            onClick={close}
          />
        }
      />
    </>
  );
}
