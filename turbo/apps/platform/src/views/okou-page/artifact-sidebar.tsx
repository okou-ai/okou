import {
  WorkspacePanelClose,
  WorkspacePanelFullscreen,
} from "./workspace-panel-toggle.tsx";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import type { ToolPanel } from "../../signals/chat-page/tool-panel.ts";
import { ArtifactPreviewContent } from "./artifact-preview-content.tsx";
import { ownedAttachment$ } from "../../signals/artifact-deletion.ts";
import type { CatalogArtifactDetail } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { Download } from "lucide-react";
import { ShareIconButton } from "./artifact-share-menu.tsx";
import {
  ArtifactDeleteButton,
  ArtifactMoreMenu,
} from "./artifact-deletion.tsx";
import { ArtifactPreviewActionGroup } from "./artifact-preview-action-group.tsx";
import { ArtifactDiagramLightbox } from "../components/artifact-diagram-lightbox.tsx";
import type { ReactNode } from "react";

import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import {
  PanelHeader,
  Button,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  PanelHeading,
  PanelTitle,
  PanelSubtitle,
  PanelBack,
  PanelBody,
  FullscreenPanel,
  useMediaQuery,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import type { ArtifactRef } from "../../signals/chat-page/thread-panel.ts";
import {
  emptyPreviewItem$,
  type ChatArtifactPreviewItem,
} from "../../signals/chat-page/chat-artifact-preview.ts";
import {
  ArtifactWindowAction,
  PendingWindowAction,
} from "./artifact-window-action.tsx";
import {
  artifactSupportsFullscreen,
  type ArtifactTitleLink,
} from "./artifact-display.ts";
import type { ArtifactMarkdownSelection } from "../components/artifact-markdown-document.tsx";
import { threadPanelSplitQuery$ } from "../../signals/chat-page/chat-layout.ts";
import type { TextPreviewComputed } from "../../signals/text-preview.ts";
import type { MarkdownPreviewTreeComputed } from "../../signals/markdown-preview-tree.ts";
import type { ZoomableImageCanvasSignals } from "../../signals/zoomable-image-canvas.ts";
import type { ChatThreadArtifactFile } from "@okouai/api-contracts/contracts/chat-threads";
import {
  ArtifactDownloadMenu,
  ArtifactMenuLoading,
  useArtifactPanelMenu,
  ArtifactShareButton,
  artifactSidebarSyncTarget,
  type ArtifactDownloadSyncTarget,
  type ArtifactImageNavigationActions,
} from "./artifact-actions.tsx";
import { ArtifactTitle, useArtifactTitle } from "./artifact-title.tsx";

// ---------------------------------------------------------------------------
// ArtifactSidebar — thread-owned pane for rendering kind-specific artifact
// previews inline, with a fullscreen toggle that swaps to a full-viewport
// layout.
// ---------------------------------------------------------------------------

type ArtifactSidebarFullscreenState = {
  readonly active: boolean;
  readonly toggle: () => void;
};

type ArtifactSidebarProps = {
  readonly artifactRef: ArtifactRef;
  readonly readOwner$: NonNullable<ArtifactDownloadSyncTarget["readOwner$"]>;
  readonly fullscreenState: ArtifactSidebarFullscreenState;
  readonly onClose: () => void;
  readonly thread: ToolPanel;
};

type ArtifactSidebarContentProps = {
  readonly catalogDetail?: CatalogArtifactDetail;
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  artifactRef: ArtifactRef;
  readOwner$?: ArtifactDownloadSyncTarget["readOwner$"];
  fullscreenState: ArtifactSidebarFullscreenState;
  imageCanvasSignals: ZoomableImageCanvasSignals;
  imageNavigation?: ArtifactImageNavigationActions;
  imageThumbnails?: ReactNode;
  item?: ChatArtifactPreviewItem;
  markdownTree$?: MarkdownPreviewTreeComputed;
  markdownSelection?: ArtifactMarkdownSelection;
  onBack?: () => void;
  onClose: () => void;
  syncTarget?: ArtifactDownloadSyncTarget;
  text$?: TextPreviewComputed;
  threadId?: string;
};

export function ArtifactSidebar({
  artifactRef,
  readOwner$,
  fullscreenState,
  onClose,
  thread,
}: ArtifactSidebarProps) {
  const detail = useLoadable(
    artifactRef.artifactReads?.item$ ?? emptyPreviewItem$,
  );
  const item = detail.state === "hasData" ? detail.data : undefined;

  const setArtifactSourceRef = useSet(thread.feedback.setArtifactSourceRef$);

  return (
    <>
      <ArtifactSidebarContent
        artifactRef={artifactRef}
        readOwner$={readOwner$}
        fullscreenState={fullscreenState}
        imageCanvasSignals={thread.panel.imageCanvas}
        item={item}
        markdownTree$={artifactRef.markdownTree$}
        markdownSelection={
          item
            ? {
                threadId: thread.threadId,
                source: {
                  type: "artifact",
                  fileId: item.file.id,
                  filenameSnapshot: item.file.filename,
                  ...(item.file.artifactId
                    ? { artifactId: item.file.artifactId }
                    : {}),
                },
                ref: setArtifactSourceRef,
              }
            : undefined
        }
        onClose={onClose}
        text$={artifactRef.text$}
        threadId={thread.threadId}
      />
      <ArtifactDiagramLightbox signals={thread.panel.diagram} />
    </>
  );
}

function useMarkdownArtifactSelection(
  selection: ArtifactMarkdownSelection | undefined,
  fullscreen: boolean,
): ArtifactMarkdownSelection | undefined {
  const splitView = useMediaQuery(useGet(threadPanelSplitQuery$));
  return splitView && !fullscreen ? selection : undefined;
}

function useSidebarDeletion(
  catalog: CatalogArtifactDetail | undefined,
  id: string | undefined,
) {
  const attachment = useLoadable(ownedAttachment$);
  if (catalog) {
    return {
      pending: false,
      target:
        catalog.accessRole === "editor" || catalog.isOwner === false
          ? undefined
          : catalog,
    };
  }
  return {
    pending: attachment.state === "loading",
    target:
      attachment.state === "hasData" && attachment.data?.id === id
        ? (attachment.data ?? undefined)
        : undefined,
  };
}

// A private catalog file can have no public share URL. Open the reader
// by file identity so it performs its own access check.
function readerUrl(detail: CatalogArtifactDetail | undefined, url: string) {
  return detail && "file" in detail
    ? artifactReferencePath(detail.file.id, detail.file.filename)
    : url;
}

type ArtifactSidebarBodyProps = Omit<
  ArtifactSidebarContentProps,
  "fullscreenState" | "imageThumbnails"
> & {
  readonly fullscreen: boolean;
  readonly toggleFullscreen: () => void;
  readonly resource: ReturnType<typeof useLoadable<string | null>>;
  readonly share: ReturnType<typeof useLoadable<string | null>>;
};

function ArtifactSidebarBody({
  catalogDetail,
  artifactKind,
  artifactRef,
  readOwner$,
  fullscreen,
  toggleFullscreen,
  imageCanvasSignals,
  imageNavigation,
  item,
  markdownTree$,
  markdownSelection,
  onBack,
  onClose,
  syncTarget: providedSyncTarget,
  text$,
  threadId,
  resource,
  share,
}: ArtifactSidebarBodyProps) {
  const shareUrl = share.state === "hasData" ? share.data : undefined;
  const { url, kind } = artifactRef;
  const file = item?.file;
  const filename = file ? file.filename : artifactRef.filename;
  const { title, subtitle, titleLink } = useArtifactTitle(
    kind,
    filename,
    file,
    catalogDetail,
  );
  const displayKind = artifactKind ?? file?.artifactKind;
  const target =
    providedSyncTarget ??
    (file ? artifactSidebarSyncTarget({ file, threadId }) : undefined);
  const syncTarget = target && readOwner$ ? { ...target, readOwner$ } : target;
  const id = catalogDetail?.id ?? syncTarget?.artifactId;
  const deletion = useSidebarDeletion(catalogDetail, id);
  return (
    <>
      <ArtifactSidebarHeader
        key={url}
        title={title}
        subtitle={subtitle}
        titleLink={titleLink}
        onBack={onBack}
        onClose={onClose}
        fullscreen={
          artifactSupportsFullscreen(kind, fullscreen) && (
            <WorkspacePanelFullscreen
              testId="artifact-sidebar-fullscreen-toggle"
              fullscreen={fullscreen}
              onToggleFullscreen={toggleFullscreen}
            />
          )
        }
        openWindow={
          <ArtifactWindowAction
            url={readerUrl(catalogDetail, url)}
            publication={
              displayKind === "hosted-site" ||
              displayKind === "presentation-html"
            }
            shareUrl={shareUrl}
          />
        }
      >
        <ArtifactSidebarPreviewActions
          shareUrl={shareUrl}
          artifactKind={displayKind}
          contentType={file ? file.contentType : artifactRef.contentType}
          kind={kind}
          shareAvailable={artifactRef.shareAvailable ?? true}
          syncTarget={syncTarget}
          filename={filename}
          url={url}
        />
        <ArtifactDeleteButton
          artifactId={id}
          favoriteUrl={url}
          target={deletion.target}
          pending={deletion.pending && artifactRef.shareAvailable !== false}
        />
      </ArtifactSidebarHeader>
      <PanelBody scrollable={false} className="bg-background">
        <ArtifactPreviewContent
          threadId={threadId}
          shareAvailable={artifactRef.shareAvailable}
          surface="sidebar"
          resource={resource}
          shareUrl={shareUrl}
          url={url}
          kind={kind}
          filename={filename}
          artifactKind={displayKind}
          imageNavigation={imageNavigation}
          imageCanvasSignals={imageCanvasSignals}
          fullscreen={fullscreen}
          markdownTree$={markdownTree$}
          markdownSelection={markdownSelection}
          text$={text$}
          unsupported={<ArtifactGenericBody filename={filename} />}
        />
      </PanelBody>
    </>
  );
}

type ArtifactSidebarSelectionProps = Omit<
  ArtifactSidebarBodyProps,
  "resource" | "share"
>;

function ArtifactSidebarSelection(props: ArtifactSidebarSelectionProps) {
  // Keep resolved URLs across in-place refreshes of the same artifact.
  // Keying this subtree by selection identity resets them on a new selection
  // so a new document is never paired with a previous document's resolved URLs.
  const { artifactRef } = props;
  const resource = useLastLoadable(
    artifactRef.kind === "image"
      ? artifactRef.imageUrl$
      : artifactRef.resourceUrl$,
  );
  const share = useLastLoadable(artifactRef.shareUrl$);
  return <ArtifactSidebarBody {...props} resource={resource} share={share} />;
}

function ArtifactSidebarGallerySelection(props: ArtifactSidebarSelectionProps) {
  // Gallery image navigation keeps the region mounted for keyboard focus
  // while switching between photos, so each new photo clears the previous URL.
  const { artifactRef } = props;
  const resource = useLoadable(
    artifactRef.kind === "image"
      ? artifactRef.imageUrl$
      : artifactRef.resourceUrl$,
  );
  const share = useLoadable(artifactRef.shareUrl$);
  return <ArtifactSidebarBody {...props} resource={resource} share={share} />;
}

export function ArtifactSidebarContent({
  catalogDetail,
  artifactKind,
  artifactRef,
  readOwner$,
  fullscreenState,
  imageCanvasSignals,
  imageNavigation,
  imageThumbnails,
  item,
  markdownTree$,
  markdownSelection,
  onBack,
  onClose,
  syncTarget,
  text$,
  threadId,
}: ArtifactSidebarContentProps) {
  const fullscreen = fullscreenState.active;
  const selection = useMarkdownArtifactSelection(markdownSelection, fullscreen);
  const toggleFullscreen = fullscreenState.toggle;
  const { url, kind } = artifactRef;
  const selectionKey = catalogDetail?.id ?? url;
  const bodyProps: ArtifactSidebarSelectionProps = {
    catalogDetail,
    artifactKind,
    artifactRef,
    readOwner$,
    fullscreen,
    toggleFullscreen,
    imageCanvasSignals,
    imageNavigation,
    item,
    markdownTree$,
    markdownSelection: selection,
    onBack,
    onClose,
    syncTarget,
    text$,
    threadId,
  };
  return (
    <FullscreenPanel
      fullscreen={fullscreen}
      onExitFullscreen={toggleFullscreen}
      data-testid="artifact-sidebar"
      scrollAnchor={
        kind === "markdown"
          ? {
              viewportSelector: '[data-slot="artifact-scroll-viewport"]',
              anchorSelector: "h1, h2, h3, h4, h5, h6, p, pre, li, tr",
            }
          : undefined
      }
    >
      {imageNavigation ? (
        <ArtifactSidebarGallerySelection {...bodyProps} />
      ) : (
        <ArtifactSidebarSelection key={selectionKey} {...bodyProps} />
      )}
      {imageThumbnails}
    </FullscreenPanel>
  );
}

export function PendingArtifactPanel({
  attachmentId,
  onBack,
  onClose,
  fullscreenState,
  children,
}: {
  readonly attachmentId?: string;
  readonly onBack?: () => void;
  readonly onClose: () => void;
  readonly fullscreenState: ArtifactSidebarFullscreenState;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.artifacts.sidebar.singularTitle;
  });
  const diagram = attachmentId?.startsWith("diagram:");
  const download = useArtifactPanelMenu("download");
  const more = useArtifactPanelMenu("more");
  return (
    <FullscreenPanel
      as="aside"
      aria-label={title}
      aria-busy
      fullscreen={fullscreenState.active}
      onExitFullscreen={fullscreenState.toggle}
    >
      <ArtifactSidebarHeader
        title={title}
        onBack={onBack}
        onClose={onClose}
        fullscreen={
          <WorkspacePanelFullscreen
            fullscreen={fullscreenState.active}
            onToggleFullscreen={fullscreenState.toggle}
          />
        }
        openWindow={!diagram && <PendingWindowAction />}
      >
        {!diagram && (
          <ShareIconButton
            ariaLabel={t(($) => {
              return $.artifacts.actions.shareArtifact;
            })}
          />
        )}
        <DropdownMenu {...download}>
          <DropdownMenuTrigger
            aria-label={t(($) => {
              return $.artifacts.actions.downloadArtifact;
            })}
            render={<Button variant="quiet" size="icon-sm" highlightWhenOpen />}
          >
            <Download />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" sideOffset={6} className="w-56">
            <ArtifactMenuLoading />
          </DropdownMenuContent>
        </DropdownMenu>
        {!diagram && (
          <ArtifactMoreMenu {...more}>
            <ArtifactMenuLoading />
          </ArtifactMoreMenu>
        )}
      </ArtifactSidebarHeader>
      {children}
    </FullscreenPanel>
  );
}

function ArtifactSidebarHeader({
  title,
  subtitle,
  titleLink,
  fullscreen,
  openWindow,
  onBack,
  onClose,
  children,
}: {
  readonly title: string;
  readonly subtitle?: string;
  readonly titleLink?: ArtifactTitleLink | null;
  readonly fullscreen: ReactNode;
  readonly openWindow: ReactNode;
  readonly onBack?: () => void;
  readonly onClose: () => void;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <PanelHeader>
      {onBack && (
        <PanelBack
          onClick={onBack}
          aria-label={t(($) => {
            return $.artifacts.actions.backToAll;
          })}
        />
      )}
      <PanelHeading className="group-has-[[data-panel-tab-row]]/panel-frame:flex group-has-[[data-panel-tab-row]]/panel-frame:items-baseline group-has-[[data-panel-tab-row]]/panel-frame:gap-2">
        <PanelTitle>
          <ArtifactTitle title={title} link={titleLink ?? null} />
        </PanelTitle>
        {subtitle && (
          <PanelSubtitle className="group-has-[[data-panel-tab-row]]/panel-frame:mt-0">
            {subtitle}
          </PanelSubtitle>
        )}
      </PanelHeading>
      <ArtifactPreviewActionGroup
        fullscreen={fullscreen}
        openWindow={openWindow}
        close={
          <WorkspacePanelClose
            onClick={onClose}
            aria-label={t(($) => {
              return $.artifacts.actions.closeArtifact;
            })}
          />
        }
      >
        {children}
      </ArtifactPreviewActionGroup>
    </PanelHeader>
  );
}

function ArtifactSidebarPreviewActions({
  shareUrl,
  artifactKind,
  contentType,
  kind,
  shareAvailable,
  syncTarget,
  filename,
  url,
}: {
  shareUrl?: string | null;
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  contentType?: string | undefined;
  kind?: ArtifactRef["kind"];
  shareAvailable: boolean;
  syncTarget?: ArtifactDownloadSyncTarget;
  filename: string;
  url: string;
}) {
  const { t } = useTranslation();
  const download = useArtifactPanelMenu("download");
  return (
    <>
      {shareAvailable && (
        <ArtifactShareButton
          surface="sidebar"
          shareUrl={shareUrl}
          ariaLabel={t(($) => {
            return $.artifacts.actions.shareArtifact;
          })}
          url={url}
        />
      )}
      <ArtifactDownloadMenu
        {...download}
        key={`${url}:${filename}`}
        ariaLabel={t(($) => {
          return $.artifacts.actions.downloadArtifact;
        })}
        artifactKind={artifactKind}
        contentType={contentType}
        previewKind={kind}
        filename={filename}
        showGoogleDriveAction={shareAvailable}
        syncTarget={syncTarget}
        url={url}
      />
    </>
  );
}

function ArtifactGenericBody({ filename }: { filename: string }) {
  const { t } = useTranslation();
  return (
    <div className="flex w-full max-w-md flex-col items-center justify-center gap-3 rounded-xl border border-border/70 bg-background p-6 text-center text-muted-foreground shadow-sm">
      <p className="text-sm">
        {t(($) => {
          return $.artifacts.preview.noInline;
        })}
      </p>
      <p className="text-xs">{filename}</p>
    </div>
  );
}
