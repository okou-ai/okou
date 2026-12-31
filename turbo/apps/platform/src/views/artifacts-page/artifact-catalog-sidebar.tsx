import {
  useClosePanel,
  useTogglePanelFullscreen,
} from "../okou-page/use-panel-actions.ts";
import type { ReactNode } from "react";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { Panel, PanelBody } from "@okouai/ui";
import { ThreadPanelHeader } from "../okou-page/workspace-panel-header.tsx";
import { Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { closeArtifactCatalogPreview$ } from "../../signals/artifacts-page/artifact-catalog-signals.ts";
import { artifactCatalogSidebar } from "../../signals/artifacts-page/artifact-catalog-instance.ts";
import {
  fromArtifactsPanel$,
  imagePreviewRequested$,
} from "../../signals/artifacts-page/artifact-location.ts";
import { openThreadArtifacts$ } from "../../signals/chat-page/panel-coordinator.ts";
import { artifactDetailPreview } from "../../signals/artifacts-page/artifact-catalog-preview.ts";
import {
  PendingArtifactPanel,
  ArtifactSidebarContent,
} from "../okou-page/artifact-sidebar.tsx";
import { ArtifactDiagramLightbox } from "../components/artifact-diagram-lightbox.tsx";

/**
 * The panel takes its width in one step, so its content fades in instead.
 * Mounted once per opening: moving between artifacts keeps it, and does not
 * fade again.
 */
function ArtifactCatalogSidebarEntry({
  children,
}: {
  readonly children: ReactNode;
}) {
  return (
    <div className="flex h-full min-h-0 w-full min-w-0 flex-col motion-safe:transition-opacity motion-safe:duration-200 motion-safe:starting:opacity-0">
      {children}
    </div>
  );
}

export function ArtifactCatalogSidebar() {
  const { t } = useTranslation();
  const open = useGet(artifactCatalogSidebar.open$);
  const detail = useLoadable(artifactCatalogSidebar.detail$);
  const image = useGet(imagePreviewRequested$);
  const fullscreen = useGet(artifactCatalogSidebar.fullscreen$);
  const toggleFullscreen = useTogglePanelFullscreen(
    artifactCatalogSidebar.toggleFullscreen$,
  );
  const close = useClosePanel(closeArtifactCatalogPreview$);
  const openArtifacts = useSet(openThreadArtifacts$);
  const onBack = useGet(fromArtifactsPanel$)
    ? () => {
        openArtifacts(null);
      }
    : undefined;
  if (!open) {
    return null;
  }
  if (detail.state === "loading") {
    return (
      <ArtifactCatalogSidebarEntry>
        <PendingArtifactPanel
          image={image}
          onBack={onBack}
          onClose={close}
          fullscreenState={{ active: fullscreen, toggle: toggleFullscreen }}
        >
          <PanelBody
            scrollable={false}
            className="flex items-center justify-center p-6 text-sm text-muted-foreground"
          >
            <Loader2 size={20} className="animate-spin" />
          </PanelBody>
        </PendingArtifactPanel>
      </ArtifactCatalogSidebarEntry>
    );
  }
  if (
    detail.state !== "hasData" ||
    !detail.data ||
    detail.data.kind === "shared-thread"
  ) {
    return (
      <ArtifactCatalogSidebarEntry>
        <Panel
          aria-label={t(($) => {
            return $.artifacts.sidebar.singularTitle;
          })}
        >
          <ThreadPanelHeader
            image={image}
            title={t(($) => {
              return $.artifacts.sidebar.singularTitle;
            })}
            closeLabel={t(($) => {
              return $.artifacts.actions.closeArtifact;
            })}
            onClose={close}
            onBack={onBack}
          />
          <PanelBody
            scrollable={false}
            className="flex items-center justify-center p-6 text-sm text-muted-foreground"
          >
            {t(($) => {
              return $.artifacts.sidebar.unavailable;
            })}
          </PanelBody>
        </Panel>
      </ArtifactCatalogSidebarEntry>
    );
  }
  const preview = artifactDetailPreview(detail.data);
  return (
    <ArtifactCatalogSidebarEntry>
      <ArtifactSidebarContent
        catalogDetail={detail.data}
        artifactRef={{
          url: preview.url,
          filename: preview.filename,
          contentType: preview.contentType,
          kind: preview.kind,
          shareAvailable:
            detail.data.accessRole !== "editor" &&
            detail.data.isOwner !== false,
          resourceUrl$: artifactCatalogSidebar.preview.resourceUrl$,
          imageUrl$: artifactCatalogSidebar.preview.imageUrl$,
          shareUrl$: artifactCatalogSidebar.preview.shareUrl$,
        }}
        artifactKind={
          detail.data.kind === "presentation"
            ? "presentation-html"
            : detail.data.kind === "hosted-site"
              ? "hosted-site"
              : undefined
        }
        fullscreenState={{ active: fullscreen, toggle: toggleFullscreen }}
        imageCanvasSignals={artifactCatalogSidebar.imageCanvas}
        text$={artifactCatalogSidebar.preview.text$}
        markdownTree$={artifactCatalogSidebar.preview.markdownTree$}
        onClose={close}
        onBack={onBack}
      />
      <ArtifactDiagramLightbox signals={artifactCatalogSidebar.diagram} />
    </ArtifactCatalogSidebarEntry>
  );
}
