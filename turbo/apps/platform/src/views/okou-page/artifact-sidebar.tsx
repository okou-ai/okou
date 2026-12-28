import type { ToolPanel } from "../../signals/chat-page/tool-panel.ts";
import { ArtifactPreviewContent } from "./artifact-preview-content.tsx";
import { ownedAttachment$ } from "../../signals/artifact-deletion.ts";
import type { CatalogArtifactDetail } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { ArtifactDeleteButton } from "./artifact-deletion.tsx";
import { ArtifactPreviewActionGroup } from "./artifact-preview-action-group.tsx";
import { ArtifactDiagramLightbox } from "../components/artifact-diagram-lightbox.tsx";
import type { ReactNode } from "react";
import { SidebarFullscreenAction } from "./sidebar-fullscreen-action.tsx";
import { ArrowLeft, ExternalLink, RotateCw, X } from "lucide-react";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { artifactSidebarReload$ } from "../../signals/external/feature-switch.ts";
import { isOfficeFilePreview } from "./office-file-preview.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../../signals/hosted-site-url-changes.ts";
import {
  panelHeaderClassName,
  Button,
  buttonVariants,
  FullscreenPanel,
  useMediaQuery,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import {
  noopArtifactReloadPreview$,
  staticArtifactReloadVersion$,
  type ArtifactRef,
} from "../../signals/chat-page/thread-panel.ts";
import {
  emptyPreviewItem$,
  type ChatArtifactPreviewItem,
} from "../../signals/chat-page/chat-artifact-preview.ts";
import { publicAttachmentUrl } from "./attachment-url.ts";
import type { ArtifactMarkdownSelection } from "../components/artifact-markdown-document.tsx";
import { THREAD_PANEL_SPLIT_MEDIA_QUERY } from "../../signals/chat-page/chat-layout.ts";
import type { TextPreviewComputed } from "../../signals/text-preview.ts";
import type { MarkdownPreviewTreeComputed } from "../../signals/markdown-preview-tree.ts";
import type { ZoomableImageCanvasSignals } from "../../signals/zoomable-image-canvas.ts";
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
  readonly thread: ToolPanel;
};

type ArtifactSidebarContentProps = {
  readonly catalogDetail?: CatalogArtifactDetail;
  actionsPending?: boolean;
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  artifactRef: ArtifactRef;
  readOwner$?: ArtifactDownloadSyncTarget["readOwner$"];
  fullscreenState: ArtifactSidebarFullscreenState;
  imageCanvasSignals: ZoomableImageCanvasSignals;
  imageNavigation?: ArtifactImageNavigationActions;
  imagePosition?: string;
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
        actionsPending={detail.state === "loading"}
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
  const splitView = useMediaQuery(THREAD_PANEL_SPLIT_MEDIA_QUERY);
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
    pending: !!id && attachment.state === "loading",
    target:
      attachment.state === "hasData" && attachment.data?.id === id
        ? (attachment.data ?? undefined)
        : undefined,
  };
}

function useSidebarReload(artifactRef: ArtifactRef, filename: string) {
  const enabled = useGet(artifactSidebarReload$);
  const reloadVersion = useGet(
    artifactRef.reloadVersion$ ?? staticArtifactReloadVersion$,
  );
  const reloadPreview = useSet(
    artifactRef.reloadPreview$ ?? noopArtifactReloadPreview$,
  );
  const previewable =
    artifactRef.kind !== "file" || isOfficeFilePreview(filename);
  const onReload =
    enabled && artifactRef.url && artifactRef.reloadPreview$ && previewable
      ? reloadPreview
      : undefined;
  return { onReload, reloadVersion };
}

export function ArtifactSidebarContent({
  catalogDetail,
  actionsPending = false,
  artifactKind,
  artifactRef,
  readOwner$,
  fullscreenState,
  imageCanvasSignals,
  imageNavigation,
  imagePosition,
  imageThumbnails,
  item,
  markdownTree$,
  markdownSelection,
  onBack,
  onClose,
  syncTarget: providedSyncTarget,
  text$,
  threadId,
}: ArtifactSidebarContentProps) {
  const fullscreen = fullscreenState.active;
  const selection = useMarkdownArtifactSelection(markdownSelection, fullscreen);
  const toggleFullscreen = fullscreenState.toggle;
  // A new selection can resolve its name before its media and download URL.
  // Never pair that name with a previous document's resolved URLs.
  const resource = useLoadable(
    artifactRef.kind === "image"
      ? artifactRef.imageUrl$
      : artifactRef.resourceUrl$,
  );

  const share = useLoadable(artifactRef.shareUrl$);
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
  const { onReload, reloadVersion } = useSidebarReload(artifactRef, filename);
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
        actionsPending={actionsPending || deletion.pending}
        sharePending={share.state === "loading"}
        managementAction={
          <ArtifactDeleteButton
            artifactId={id}
            favoriteUrl={url}
            target={deletion.target}
          />
        }
        shareUrl={shareUrl}
        title={title}
        imagePosition={imagePosition}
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
        onReload={onReload}
        reloading={resource.state === "loading"}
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
          reloadKey={reloadVersion}
          text$={text$}
          unsupported={<ArtifactGenericBody filename={filename} />}
        />
      </div>
      {imageThumbnails}
    </FullscreenPanel>
  );
}

function ArtifactSidebarHeader({
  imagePosition,
  actionsPending,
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
  onReload,
  reloading,
  onToggleFullscreen,
  onClose,
}: {
  actionsPending: boolean;
  sharePending: boolean;
  managementAction: ReactNode;
  shareUrl?: string | null;
  imagePosition?: string;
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
  onReload?: () => void;
  reloading: boolean;
  onToggleFullscreen: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();

  return (
    <header className={panelHeaderClassName}>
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
        <div className="flex items-center gap-2 text-sm font-medium text-foreground">
          <span className="truncate">
            <ArtifactTitle title={title} link={titleLink} />
          </span>
          {imagePosition && (
            <span
              className="shrink-0 text-xs font-normal tabular-nums text-muted-foreground"
              aria-live="polite"
            >
              {imagePosition}
            </span>
          )}
        </div>
        {subtitle && (
          <div className="mt-0.5 truncate text-xs text-muted-foreground">
            {subtitle}
          </div>
        )}
      </div>
      <ArtifactSidebarActions
        actionsPending={actionsPending}
        sharePending={sharePending}
        managementAction={managementAction}
        shareUrl={shareUrl}
        artifactKind={artifactKind}
        contentType={contentType}
        fullscreen={fullscreen}
        kind={kind}
        onClose={onClose}
        onReload={onReload}
        reloading={reloading}
        onToggleFullscreen={onToggleFullscreen}
        shareAvailable={shareAvailable}
        syncTarget={syncTarget}
        filename={filename}
        url={url}
      />
    </header>
  );
}

function ArtifactSidebarActions({
  actionsPending,
  sharePending,
  managementAction,
  shareUrl,
  artifactKind,
  contentType,
  fullscreen,
  kind,
  onClose,
  onReload,
  reloading,
  onToggleFullscreen,
  shareAvailable,
  syncTarget,
  filename,
  url,
}: {
  actionsPending: boolean;
  sharePending: boolean;
  managementAction: ReactNode;
  shareUrl?: string | null;
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  contentType?: string | undefined;
  fullscreen: boolean;
  kind?: ArtifactRef["kind"];
  onClose: () => void;
  onReload?: () => void;
  reloading: boolean;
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
        {!onReload && (
          <SidebarFullscreenAction
            testId="artifact-sidebar-fullscreen-toggle"
            fullscreen={fullscreen}
            onToggleFullscreen={onToggleFullscreen}
          />
        )}
      </ArtifactPreviewActionGroup>
      {onReload && (
        <>
          <ArtifactReloadAction onReload={onReload} reloading={reloading} />
          <SidebarFullscreenAction
            testId="artifact-sidebar-fullscreen-toggle"
            fullscreen={fullscreen}
            onToggleFullscreen={onToggleFullscreen}
          />
        </>
      )}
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

function ArtifactReloadAction({
  onReload,
  reloading,
}: {
  onReload: () => void;
  reloading: boolean;
}) {
  const { t } = useTranslation();
  return (
    <Button
      showTooltip
      tooltipSide="bottom"
      type="button"
      onClick={onReload}
      aria-label={t(($) => {
        return $.artifacts.actions.reloadPreview;
      })}
      aria-busy={reloading || undefined}
      data-testid="artifact-sidebar-reload"
      variant="quiet"
      size="icon-sm"
    >
      <RotateCw size={16} className={reloading ? "animate-spin" : undefined} />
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
