import { ArtifactPreviewContent } from "./artifact-preview-content.tsx";
import { useArtifactImageNavigation } from "./artifact-image-navigation-region.tsx";
import type { ArtifactDeletionOrigin } from "../../signals/artifact-deletion-origin.ts";
import { ArtifactDeleteButton } from "./artifact-deletion.tsx";
import { ArtifactPreviewActionGroup } from "./artifact-preview-action-group.tsx";
import { ArtifactDiagramLightbox } from "../components/artifact-diagram-lightbox.tsx";
import type { ReactNode } from "react";
import { ArrowLeft, Maximize2, Minimize2, ExternalLink, X } from "lucide-react";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../../signals/hosted-site-url-changes.ts";
import {
  Button,
  buttonVariants,
  FullscreenPanel,
  useMediaQuery,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import type { ArtifactRef } from "../../signals/chat-page/thread-sidebar.ts";
import {
  emptyPreviewItem$,
  type ChatArtifactPreviewItem,
} from "../../signals/chat-page/chat-artifact-preview.ts";
import { publicAttachmentUrl } from "./attachment-url.ts";
import type { ArtifactMarkdownSelection } from "../components/artifact-markdown-document.tsx";
import { THREAD_SIDEBAR_SPLIT_MEDIA_QUERY } from "../../signals/chat-page/chat-layout.ts";
import type { TextPreviewComputed } from "../../signals/text-preview.ts";
import type { MarkdownPreviewTreeComputed } from "../../signals/markdown-preview-tree.ts";
import type { ZoomableImageCanvasSignals } from "../../signals/zoomable-image-canvas.ts";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import type { ChatThreadArtifactFile } from "@okouai/api-contracts/contracts/chat-threads";
import {
  ArtifactActionSeparator,
  ArtifactActionTooltip,
  ArtifactDownloadMenu,
  ArtifactShareButton,
  artifactSidebarSyncTarget,
  type ArtifactDownloadSyncTarget,
  type ArtifactImageNavigationActions,
} from "./artifact-actions.tsx";
import type { ArtifactTitleLink } from "./artifact-display.ts";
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
  readonly thread: ChatPanelSignals;
};

type ArtifactSidebarContentProps = {
  readonly viewerOnly?: boolean;
  actionsPending?: boolean;
  artifactId?: string;
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  artifactRef: ArtifactRef;
  readOwner$?: ArtifactDownloadSyncTarget["readOwner$"];
  fullscreenState: ArtifactSidebarFullscreenState;
  imageCanvasSignals: ZoomableImageCanvasSignals;
  imageNavigation?: ArtifactImageNavigationActions;
  item?: ChatArtifactPreviewItem;
  markdownTree$?: MarkdownPreviewTreeComputed;
  markdownSelection?: ArtifactMarkdownSelection;
  onBack?: () => void;
  onClose: () => void;
  /** The surface deleting the artifact; it decides what follows. */
  deletionOrigin: ArtifactDeletionOrigin;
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
  const imageNavigation = useArtifactImageNavigation(
    thread.imageNavigation.sidebar,
  );
  return (
    <>
      <ArtifactSidebarContent
        actionsPending={detail.state === "loading"}
        artifactRef={artifactRef}
        readOwner$={readOwner$}
        fullscreenState={fullscreenState}
        imageCanvasSignals={thread.sidebar.imageCanvas}
        imageNavigation={imageNavigation}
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
        deletionOrigin={{ kind: "thread-sidebar", threadId: thread.threadId }}
        text$={artifactRef.text$}
        threadId={thread.threadId}
      />
      <ArtifactDiagramLightbox signals={thread.sidebar.diagram} />
    </>
  );
}

function useMarkdownArtifactSelection(
  selection: ArtifactMarkdownSelection | undefined,
  fullscreen: boolean,
): ArtifactMarkdownSelection | undefined {
  const splitView = useMediaQuery(THREAD_SIDEBAR_SPLIT_MEDIA_QUERY);
  return splitView && !fullscreen ? selection : undefined;
}

export function ArtifactSidebarContent({
  viewerOnly = false,
  actionsPending = false,
  artifactId,
  artifactKind,
  artifactRef,
  readOwner$,
  fullscreenState,
  imageCanvasSignals,
  imageNavigation,
  item,
  markdownTree$,
  markdownSelection,
  onBack,
  onClose,
  deletionOrigin,
  syncTarget: providedSyncTarget,
  text$,
  threadId,
}: ArtifactSidebarContentProps) {
  const fullscreen = fullscreenState.active;
  const selection = useMarkdownArtifactSelection(markdownSelection, fullscreen);
  const toggleFullscreen = fullscreenState.toggle;
  const resource = useLastLoadable(
    artifactRef.kind === "image"
      ? artifactRef.imageUrl$
      : artifactRef.resourceUrl$,
  );

  const share = useLoadable(artifactRef.shareUrl$);
  const shareUrl = useLastResolved(artifactRef.shareUrl$);
  const { url, kind } = artifactRef;
  const file = item?.file;
  const filename = file ? file.filename : artifactRef.filename;
  const { title, subtitle, titleLink } = useArtifactTitle(kind, filename, file);
  const displayKind = artifactKind ?? file?.artifactKind;
  const target =
    providedSyncTarget ??
    (file ? artifactSidebarSyncTarget({ file, threadId }) : undefined);
  const syncTarget = target && readOwner$ ? { ...target, readOwner$ } : target;
  const id = artifactId ?? syncTarget?.artifactId;
  return (
    <FullscreenPanel
      fullscreen={fullscreen}
      className={
        fullscreen ? "h-viewport max-h-viewport min-h-viewport" : undefined
      }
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
      <ArtifactSidebarHeader
        actionsPending={actionsPending}
        artifactId={viewerOnly ? undefined : id}
        sharePending={share.state === "loading"}
        managementAction={
          <ArtifactDeleteButton
            artifactId={id}
            favoriteUrl={url}
            origin={deletionOrigin}
            menu
          />
        }
        shareUrl={shareUrl}
        title={title}
        filename={filename}
        kind={kind}
        artifactKind={displayKind}
        contentType={file ? file.contentType : artifactRef.contentType}
        subtitle={subtitle}
        titleLink={titleLink}
        shareAvailable={artifactRef.shareAvailable ?? true}
        syncTarget={syncTarget}
        url={url}
        fullscreen={fullscreen}
        onBack={onBack}
        onToggleFullscreen={toggleFullscreen}
        onClose={onClose}
      />
      <div className="min-h-0 flex-1 overflow-hidden bg-background">
        <ArtifactPreviewContent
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
          markdownSelection={selection}
          text$={text$}
          unsupported={<ArtifactGenericBody filename={filename} />}
        />
      </div>
    </FullscreenPanel>
  );
}

function ArtifactSidebarHeader({
  actionsPending,
  artifactId,
  sharePending,
  managementAction,
  shareUrl,
  title,
  filename,
  kind,
  artifactKind,
  contentType,
  subtitle,
  titleLink,
  shareAvailable,
  syncTarget,
  url,
  fullscreen,
  onBack,
  onToggleFullscreen,
  onClose,
}: {
  actionsPending: boolean;
  artifactId?: string;
  sharePending: boolean;
  managementAction: ReactNode;
  shareUrl?: string | null;
  title: string;
  filename: string;
  kind?: ArtifactRef["kind"];
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  contentType?: string | undefined;
  subtitle: string;
  titleLink: ArtifactTitleLink | null;
  shareAvailable: boolean;
  syncTarget?: ArtifactDownloadSyncTarget;
  url: string;
  fullscreen: boolean;
  onBack?: () => void;
  onToggleFullscreen: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();

  return (
    <div className="flex min-h-14 shrink-0 items-center gap-3 border-b border-border/60 px-4 py-2">
      {onBack && (
        <Button
          showTooltip
          tooltipSide="bottom"
          type="button"
          onClick={onBack}
          aria-label={t(($) => {
            return $.artifacts.actions.backToAll;
          })}
          variant="quiet"
          size="icon-sm"
          className="shrink-0"
        >
          <ArrowLeft size={16} />
        </Button>
      )}
      <div className="min-w-0 flex-1">
        <div className="truncate text-sm font-medium text-foreground">
          <ArtifactTitle title={title} link={titleLink} />
        </div>
        {subtitle && (
          <div className="mt-0.5 truncate text-xs text-muted-foreground">
            {subtitle}
          </div>
        )}
      </div>
      <ArtifactSidebarActions
        actionsPending={actionsPending}
        artifactId={artifactId}
        sharePending={sharePending}
        managementAction={managementAction}
        shareUrl={shareUrl}
        artifactKind={artifactKind}
        contentType={contentType}
        fullscreen={fullscreen}
        kind={kind}
        onClose={onClose}
        onToggleFullscreen={onToggleFullscreen}
        shareAvailable={shareAvailable}
        syncTarget={syncTarget}
        filename={filename}
        url={url}
      />
    </div>
  );
}

function ArtifactSidebarActions({
  actionsPending,
  artifactId,
  sharePending,
  managementAction,
  shareUrl,
  artifactKind,
  contentType,
  fullscreen,
  kind,
  onClose,
  onToggleFullscreen,
  shareAvailable,
  syncTarget,
  filename,
  url,
}: {
  actionsPending: boolean;
  artifactId?: string;
  sharePending: boolean;
  managementAction: ReactNode;
  shareUrl?: string | null;
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  contentType?: string | undefined;
  fullscreen: boolean;
  kind?: ArtifactRef["kind"];
  onClose: () => void;
  onToggleFullscreen: () => void;
  shareAvailable: boolean;
  syncTarget?: ArtifactDownloadSyncTarget;
  filename: string;
  url: string;
}) {
  return (
    <div className="flex shrink-0 items-center gap-1">
      <ArtifactPreviewActionGroup
        key={url}
        artifactId={artifactId}
        metadataPending={actionsPending}
        shareAvailable={shareAvailable}
        sharePending={sharePending}
        shareUrl={shareUrl}
        surface="sidebar"
        url={url}
      >
        {url && (
          <ArtifactSidebarPreviewActions
            managementAction={managementAction}
            shareUrl={shareUrl}
            artifactKind={artifactKind}
            contentType={contentType}
            kind={kind}
            shareAvailable={shareAvailable}
            syncTarget={syncTarget}
            filename={filename}
            url={url}
          />
        )}
        <ArtifactActionSeparator />
        <ArtifactFullscreenAction
          fullscreen={fullscreen}
          onToggleFullscreen={onToggleFullscreen}
        />
      </ArtifactPreviewActionGroup>
      <ArtifactCloseAction onClose={onClose} />
    </div>
  );
}

function ArtifactSidebarPreviewActions({
  managementAction,
  shareUrl,
  artifactKind,
  contentType,
  kind,
  shareAvailable,
  syncTarget,
  filename,
  url,
}: {
  managementAction: ReactNode;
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
  return (
    <>
      {kind === "html" && <ArtifactOpenExternalAction url={url} />}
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
      {managementAction}
    </>
  );
}

function ArtifactOpenExternalAction({ url }: { url: string }) {
  const { t } = useTranslation();
  const changes = useGet(hostedSiteUrlChanges$);
  return (
    <ArtifactActionTooltip
      label={t(($) => {
        return $.artifacts.actions.openNewTab;
      })}
    >
      <a
        href={currentHostedSiteUrl(publicAttachmentUrl(url), changes)}
        target="_blank"
        rel="noopener noreferrer"
        aria-label={t(($) => {
          return $.artifacts.actions.openNewTab;
        })}
        data-testid="artifact-sidebar-open-external"
        className={buttonVariants({ variant: "quiet", size: "icon-sm" })}
      >
        <ExternalLink size={16} />
      </a>
    </ArtifactActionTooltip>
  );
}

function ArtifactFullscreenAction({
  fullscreen,
  onToggleFullscreen,
}: {
  fullscreen: boolean;
  onToggleFullscreen: () => void;
}) {
  const { t } = useTranslation();
  const label = fullscreen
    ? t(($) => {
        return $.artifacts.actions.exitFullscreen;
      })
    : t(($) => {
        return $.artifacts.actions.enterFullscreen;
      });
  return (
    <Button
      showTooltip
      tooltipSide="bottom"
      type="button"
      onClick={onToggleFullscreen}
      aria-label={label}
      data-testid="artifact-sidebar-fullscreen-toggle"
      variant="quiet"
      size="icon-sm"
      className="hidden xl:inline-flex"
    >
      {fullscreen ? <Minimize2 size={16} /> : <Maximize2 size={16} />}
    </Button>
  );
}

function ArtifactCloseAction({ onClose }: { onClose: () => void }) {
  const { t } = useTranslation();
  return (
    <Button
      showTooltip
      tooltipSide="bottom"
      type="button"
      onClick={onClose}
      aria-label={t(($) => {
        return $.artifacts.actions.closeArtifact;
      })}
      data-testid="artifact-sidebar-close"
      variant="quiet"
      size="icon-sm"
    >
      <X size={16} />
    </Button>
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
