import { SidebarFullscreenAction } from "./sidebar-fullscreen-action.tsx";
import { ArtifactWindowAction } from "./artifact-window-action.tsx";
import { useDesktopFileMenu } from "./desktop-menu.ts";
import {
  useAttachmentLink,
  useOpenAttachmentPreview,
} from "./attachment-link.ts";
import { AttachmentDownloadProgress } from "./attachment-download-progress.tsx";
import { contentTypeForBodyPreviewKind } from "../../signals/chat-page/parse-body-blocks.ts";
import { attachmentOpenLabel } from "./attachment-preview.tsx";
import type { ChatThreadArtifactFile } from "@okouai/api-contracts/contracts/chat-threads";
import { ArtifactPreviewContent } from "./artifact-preview-content.tsx";
import { galleryPreview } from "./image-panel.tsx";
import { galleryImageId } from "../../signals/chat-page/image-gallery.ts";
import { ArtifactLightboxMenu } from "./artifact-deletion.tsx";
import { ArtifactPreviewActionGroup } from "./artifact-preview-action-group.tsx";
import {
  ArtifactPreviewCloseButton,
  ArtifactPreviewDialogFrame,
} from "./artifact-preview-dialog-frame.tsx";
import {
  AttachmentError,
  AttachmentFile,
  AttachmentMedia,
  AttachmentRemove,
  AttachmentRetry,
  AttachmentRow,
  AttachmentTile,
  type AttachmentProgress,
  PanelAction,
  Panel,
  PanelHeader,
  PanelHeading,
  PanelTitle,
  PanelSubtitle,
  Button,
  DialogBody,
  cn,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Columns2, Download, Image, Loader2, Video } from "lucide-react";
import type { ChatAttachment } from "../../signals/okou-page/chat-draft";
import type { AttachmentPreviewSignals } from "../../signals/attachment-resource-url.ts";
import { emptyPreviewItem$ } from "../../signals/chat-page/chat-artifact-preview.ts";
import { downloadAttachment$ } from "../../signals/attachment-download.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import type { ImageLoadSignals } from "../../signals/image-load.ts";
import type { TextPreviewComputed } from "../../signals/text-preview.ts";
import {
  attachmentLightboxImageCanvasSignals,
  lightboxUrl$,
  lightboxGallery$,
  navigateImageLightbox$,
  lightboxDialogFullscreen$,
  openAttachmentLightbox$,
  openLightboxInSplitView$,
  toggleLightboxDialogFullscreen$,
  type AttachmentLightboxState,
} from "../../signals/okou-page/attachment-chips.ts";
import {
  FilePreviewIcon,
  getFilePreviewIconMeta,
} from "./file-preview-icon.tsx";
import { attachmentFilenameFromUrl } from "./attachment-url.ts";
import {
  ArtifactDownloadMenu,
  ArtifactShareButton,
  artifactSidebarSyncTarget,
  type ArtifactImageNavigationActions,
} from "./artifact-actions.tsx";
import { artifactSupportsFullscreen } from "./artifact-display.ts";
import { ArtifactTitle, useArtifactTitle } from "./artifact-title.tsx";
import type { ZoomableImageCanvasSignals } from "../../signals/zoomable-image-canvas.ts";
import { isOfficeFilePreview } from "./office-file-preview.ts";

type DocumentAttachmentPreviewKind =
  "markdown" | "text" | "json" | "csv" | "html" | "pdf";

function ArtifactDialogSplitViewButton({ onClick }: { onClick: () => void }) {
  const { t } = useTranslation();
  return (
    <PanelAction
      aria-label={t(($) => {
        return $.artifacts.actions.openSplitView;
      })}
      onClick={onClick}
    >
      <Columns2 />
    </PanelAction>
  );
}

function artifactDialogFilename(preview: AttachmentLightboxState): string {
  return "filename" in preview && preview.filename
    ? preview.filename
    : attachmentFilenameFromUrl(preview.url);
}

// No preview is a terminal screen, so it has to carry the one action that
// still works on the file: taking it away.
function ArtifactDialogGenericFileBody({
  artifact,
  filename,
  preview,
}: {
  artifact: ChatThreadArtifactFile | undefined;
  filename: string;
  preview: AttachmentLightboxState;
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const [downloadLoadable, downloadAttachment] =
    useLoadableSet(downloadAttachment$);
  const downloading = downloadLoadable.state === "loading";
  const downloadMetadata = artifact ?? preview;
  return (
    <div className="flex w-full max-w-md flex-col items-center justify-center gap-4 p-6 text-center">
      <FilePreviewIcon filename={filename} size="lg" />
      <div className="flex flex-col gap-1">
        <p className="break-all text-sm font-medium text-foreground">
          {filename}
        </p>
        <p className="text-xs text-muted-foreground">
          {t(($) => {
            return $.artifacts.preview.noInline;
          })}
        </p>
      </div>
      {downloadLoadable.state === "hasError" && (
        <p role="alert" className="text-xs text-destructive">
          {t(($) => {
            return $.artifacts.toasts.downloadFailed;
          })}
        </p>
      )}
      <Button
        type="button"
        size="sm"
        disabled={downloading}
        aria-busy={downloading}
        onClick={() => {
          captureArtifactAction({
            action: "download",
            surface: "file_preview",
            artifact_type: artifactDownloadType({
              filename,
              contentType: downloadMetadata.contentType,
              artifactKind: downloadMetadata.artifactKind,
              previewKind: preview.kind,
            }),
          });
          detach(
            downloadAttachment({ filename, url: preview.url }, viewSignal),
            Reason.DomCallback,
            "artifact download",
          );
        }}
      >
        {downloading ? (
          <AttachmentDownloadProgress
            label={t(($) => {
              return $.artifacts.actions.download;
            })}
            url={preview.url}
            className="size-3.5"
          />
        ) : (
          <Download size={14} aria-hidden />
        )}
        {t(($) => {
          return $.artifacts.actions.download;
        })}
      </Button>
      {downloadLoadable.state === "hasError" && (
        <p role="alert" className="text-xs text-destructive">
          {t(($) => {
            return $.artifacts.toasts.downloadFailed;
          })}
        </p>
      )}
    </div>
  );
}

interface ArtifactPreviewBodyProps {
  artifact: ChatThreadArtifactFile | undefined;
  focusHtmlOnMount?: boolean;
  fullscreen: boolean;
  imageCanvasSignals: ZoomableImageCanvasSignals;
  imageNavigation?: ArtifactImageNavigationActions;
  preview: AttachmentLightboxState;
}

export function ArtifactPreviewBody(props: ArtifactPreviewBodyProps) {
  // A previously resolved document grant must never render as an image, or vice versa.
  return (
    <DialogPreview
      key={props.preview.kind === "image" ? "image" : "file"}
      {...props}
    />
  );
}

function DialogPreview({
  artifact,
  focusHtmlOnMount = true,
  fullscreen,
  imageCanvasSignals,
  imageNavigation,
  preview,
}: ArtifactPreviewBodyProps) {
  const filename = artifactDialogFilename(preview);
  // Images have their own decoded URL and error. All other kinds use the file grant.
  const resource = useLoadable(
    preview.kind === "image" ? preview.imageUrl$ : preview.resourceUrl$,
  );
  return (
    <ArtifactPreviewContent
      threadId={preview.threadId}
      shareAvailable={preview.shareAvailable}
      surface="dialog"
      resource={resource}
      resourceUrl$={preview.resourceUrl$}
      shareUrl$={preview.shareUrl$}
      kind={preview.kind}
      url={preview.url}
      filename={filename}
      artifactKind={artifact?.artifactKind}
      fullscreen={fullscreen}
      focusHtmlOnMount={focusHtmlOnMount}
      imageCanvasSignals={imageCanvasSignals}
      imageNavigation={imageNavigation}
      text$={"text$" in preview ? preview.text$ : undefined}
      markdownTree$={
        preview.kind === "markdown" ? preview.markdownTree$ : undefined
      }
      unsupported={
        <ArtifactDialogGenericFileBody
          artifact={artifact}
          filename={filename}
          preview={preview}
        />
      }
    />
  );
}

function ArtifactPreviewDialogActions({
  artifact,
  fullscreen,
  preview,
}: {
  artifact: ChatThreadArtifactFile | undefined;
  fullscreen: boolean;
  preview: AttachmentLightboxState;
}) {
  const { t } = useTranslation();
  const rootSignal = useGet(rootSignal$);
  const openLightboxInSplitView = useSet(openLightboxInSplitView$);
  const toggleLightboxDialogFullscreen = useSet(
    toggleLightboxDialogFullscreen$,
  );
  const share = useLoadable(preview.shareUrl$);
  const shareUrl = share.state === "hasData" ? share.data : undefined;
  const downloadMetadata = artifact ?? preview;
  const filename = artifact?.filename ?? artifactDialogFilename(preview);
  const showShare = preview.shareAvailable !== false;
  const showSplitView = preview.splitViewAvailable !== false;
  const openInSplitView = () => {
    openLightboxInSplitView(preview, rootSignal);
  };
  return (
    <ArtifactPreviewActionGroup
      key={preview.url}
      splitView={
        showSplitView && (
          <ArtifactDialogSplitViewButton onClick={openInSplitView} />
        )
      }
      fullscreen={
        artifactSupportsFullscreen(preview.kind) && (
          <SidebarFullscreenAction
            alwaysVisible
            fullscreen={fullscreen}
            onToggleFullscreen={() => {
              toggleLightboxDialogFullscreen();
            }}
          />
        )
      }
      openWindow={
        <ArtifactWindowAction
          url={preview.url}
          image={
            preview.kind === "image" && preview.groupId && preview.threadId
              ? {
                  groupId: preview.groupId,
                  threadId: preview.threadId,
                  imageId: galleryImageId(preview.url),
                }
              : undefined
          }
          publication={
            preview.artifactKind === "hosted-site" ||
            preview.artifactKind === "presentation-html"
          }
          shareUrl={shareUrl}
        />
      }
      close={<ArtifactPreviewCloseButton />}
    >
      {showShare && (
        <ArtifactShareButton
          surface="dialog"
          shareUrl={shareUrl}
          ariaLabel={t(($) => {
            return $.artifacts.actions.share;
          })}
          url={preview.url}
        />
      )}
      <ArtifactDownloadMenu
        surface="dialog"
        key={`${preview.url}:${filename}`}
        ariaLabel={t(($) => {
          return $.artifacts.actions.downloadOptions;
        })}
        artifactKind={downloadMetadata.artifactKind}
        contentType={downloadMetadata.contentType}
        previewKind={preview.kind}
        filename={filename}
        syncTarget={
          artifact
            ? artifactSidebarSyncTarget({
                file: artifact,
                threadId: preview.threadId,
              })
            : undefined
        }
        url={preview.url}
      />
      <ArtifactLightboxMenu
        url={preview.url}
        artifactId={artifact?.artifactId}
      />
    </ArtifactPreviewActionGroup>
  );
}

function ArtifactPreviewDialogHeaderActions({
  artifact,
  preview,
}: {
  artifact: ChatThreadArtifactFile | undefined;
  preview: AttachmentLightboxState;
}) {
  const fullscreen = useGet(lightboxDialogFullscreen$);

  return (
    <ArtifactPreviewDialogActions
      artifact={artifact}
      fullscreen={fullscreen}
      preview={preview}
    />
  );
}

function ArtifactPreviewDialogBody({
  artifact,
  imageNavigation,
  preview,
}: {
  artifact: ChatThreadArtifactFile | undefined;
  imageNavigation?: ArtifactImageNavigationActions;
  preview: AttachmentLightboxState;
}) {
  const fullscreen = useGet(lightboxDialogFullscreen$);

  return (
    <ArtifactPreviewBody
      artifact={artifact}
      fullscreen={fullscreen}
      imageCanvasSignals={attachmentLightboxImageCanvasSignals}
      imageNavigation={imageNavigation}
      preview={preview}
    />
  );
}

function ArtifactPreviewDialog({
  preview,
}: {
  preview: AttachmentLightboxState;
}) {
  const { t } = useTranslation();
  const detail = useLoadable(preview.artifactReads?.item$ ?? emptyPreviewItem$);
  const artifact = detail.state === "hasData" ? detail.data?.file : undefined;
  const images = useLoadable(lightboxGallery$);
  const navigate = useSet(navigateImageLightbox$);
  const gallery = images.state === "hasData" ? images.data : null;
  const selection =
    gallery && preview.threadId
      ? galleryPreview(
          gallery,
          galleryImageId(preview.url),
          preview.threadId,
          (entry) => {
            navigate(preview, entry.ref);
          },
        )
      : undefined;
  const filename = artifact?.filename ?? artifactDialogFilename(preview);
  const { title, subtitle, titleLink } = useArtifactTitle(
    preview.kind,
    filename,
    artifact,
  );
  return (
    <ArtifactPreviewDialogFrame
      ariaLabel={t(
        ($) => {
          return $.artifacts.preview.dialogLabel;
        },
        { filename: title },
      )}
      kind={preview.kind}
    >
      <Panel
        render={<div />}
        className="relative flex-1 overflow-hidden text-foreground"
        data-testid="attachment-lightbox-panel"
      >
        <PanelHeader>
          <PanelHeading>
            <PanelTitle>
              <ArtifactTitle title={title} link={titleLink} />
            </PanelTitle>
            <PanelSubtitle>{subtitle}</PanelSubtitle>
          </PanelHeading>
          <ArtifactPreviewDialogHeaderActions
            artifact={artifact}
            preview={preview}
          />
        </PanelHeader>
        <DialogBody className="overflow-hidden bg-background">
          <ArtifactPreviewDialogBody
            artifact={artifact}
            imageNavigation={selection?.imageNavigation}
            preview={preview}
          />
        </DialogBody>
        {selection?.imageThumbnails}
      </Panel>
    </ArtifactPreviewDialogFrame>
  );
}

export function AttachmentLightbox() {
  const preview = useGet(lightboxUrl$);

  if (!preview) {
    return null;
  }

  return <ArtifactPreviewDialog preview={preview} />;
}

// ---------------------------------------------------------------------------
// FileAttachmentChip — compact chip shown inside sent message bubbles
// ---------------------------------------------------------------------------

// Shared visual shape for file attachment chips. Keeps a fixed h-7 (28px)
// height regardless of upload state, with the filename always visible and
// truncated with an ellipsis past max-w-[240px].
const FILE_CHIP_CLASSES =
  "inline-flex h-7 max-w-[240px] items-center gap-1.5 rounded-md border border-foreground/15 bg-background/80 px-1.5 transition-colors";

function FileChipBody({
  filename,
  contentType,
  testId,
}: {
  filename: string;
  contentType?: string;
  testId: string;
}) {
  return (
    <>
      <FilePreviewIcon
        filename={filename}
        contentType={contentType}
        size="sm"
        className="shrink-0"
        testId={testId}
      />
      <span className="min-w-0 truncate text-xs font-medium">{filename}</span>
    </>
  );
}

export function FileAttachmentChip({
  kind,
  threadId,
  filename,
  contentType,
  preview,
  previewSupported,
  shareAvailable,
  splitViewAvailable,
  text$,
  url,
}: {
  kind: DocumentAttachmentPreviewKind | "file" | "audio";
  filename: string;
  contentType?: string;
  preview?: AttachmentPreviewSignals;
  previewSupported?: boolean;
  shareAvailable?: boolean;
  splitViewAvailable?: boolean;
  text$?: TextPreviewComputed;
  url: string;
  threadId?: string;
}) {
  const { t } = useTranslation();
  const download = useSet(downloadAttachment$);
  const open = useSet(openAttachmentLightbox$);
  const viewSignal = useViewSignal();
  const isDocument = kind !== "audio" && kind !== "file";
  const canPreview =
    kind !== "file" || (previewSupported ?? isOfficeFilePreview(filename));
  const label =
    kind !== "file"
      ? attachmentOpenLabel(t, kind, filename)
      : canPreview
        ? t(
            ($) => {
              return $.chat.attachments.previewFile;
            },
            { filename },
          )
        : t(
            ($) => {
              return $.artifacts.attachments.download;
            },
            { filename },
          );
  function activate() {
    if (!canPreview) {
      captureArtifactAction({
        action: "download",
        surface: "attachment_chip",
        artifact_type: artifactDownloadType({ filename, contentType }),
      });
      return download({ filename, url }, viewSignal);
    }
    const input = {
      threadId,
      url,
      filename,
      preview,
      shareAvailable,
      splitViewAvailable,
    };
    return open(
      isDocument ? { ...input, kind, text$ } : { ...input, kind, contentType },
      viewSignal,
    );
  }
  const link = useAttachmentLink(
    canPreview ? null : { filename, url, contentType },
  );
  const menu = useDesktopFileMenu();
  const props = {
    onContextMenu: (event: React.MouseEvent) => {
      menu(event, {
        url,
        filename,
        threadId,
        shareAvailable: canPreview && shareAvailable !== false,
        preview: canPreview ? activate : undefined,
      });
    },
    "aria-label": label,
    className: `${FILE_CHIP_CLASSES} hover:bg-state-hover`,
  };
  const body = (
    <FileChipBody
      filename={filename}
      contentType={
        isDocument ? contentTypeForBodyPreviewKind(kind) : contentType
      }
      testId="attachment-chip-file-icon"
    />
  );
  return link ? (
    <a
      href={link.href}
      target="_blank"
      rel="noopener noreferrer"
      onClick={link.onClick}
      {...props}
    >
      {body}
    </a>
  ) : (
    <button
      type="button"
      onClick={() => {
        return detach(activate(), Reason.DomCallback);
      }}
      {...props}
    >
      {body}
    </button>
  );
}

// ---------------------------------------------------------------------------
// ComposerAttachment — a tile shown in the composer before the message is sent
// ---------------------------------------------------------------------------

/**
 * The attachment owns its source through upload completion. Restored drafts
 * use the same presigned source as sent messages. Keep the button and media
 * mounted while the upload state changes so the thumbnail does not flash.
 */
function ComposerMediaPreviewContent({
  preview,
  kind,
  load,
  loaded,
  url,
}: {
  preview: AttachmentPreviewSignals;
  kind: "image" | "video";
  load: ImageLoadSignals;
  loaded: boolean;
  url: string;
}) {
  const markLoaded = useSet(load.loaded$);
  const markFailed = useSet(load.failed$);
  const resolvedUrl =
    useLastResolved(
      kind === "video" ? preview.resourceUrl$ : preview.thumbnailUrl$,
    ) ?? null;

  const cover = useLoadable(
    kind === "video" ? preview.coverSource$ : emptyPreviewItem$,
  );
  const poster =
    kind === "video" && cover.state === "hasData" ? cover.data?.url : undefined;
  if (resolvedUrl === null || (kind === "video" && cover.state === "loading")) {
    return null;
  }

  if (kind === "video" && !poster) {
    return (
      <video
        key={url}
        src={`${resolvedUrl.split("#")[0]}#t=0.001`}
        muted
        playsInline
        preload="metadata"
        aria-hidden="true"
        onLoadedData={markLoaded}
        onError={markFailed}
        className={cn(
          "absolute inset-0 size-full object-cover motion-safe:transition-opacity motion-safe:duration-150 motion-safe:ease-out",
          !loaded && "opacity-0",
        )}
      />
    );
  }

  return (
    <img
      key={url}
      src={poster ?? resolvedUrl}
      alt=""
      loading="lazy"
      onLoad={markLoaded}
      onError={markFailed}
      className={cn(
        "absolute inset-0 size-full object-cover motion-safe:transition-opacity motion-safe:duration-150 motion-safe:ease-out",
        !loaded && "opacity-0",
      )}
    />
  );
}

function ComposerMediaTile({
  attachment,
  kind,
  progress,
}: {
  attachment: ChatAttachment;
  kind: "image" | "video";
  progress: AttachmentProgress | undefined;
}) {
  const { t } = useTranslation();
  const preview = useLastResolved(attachment.preview$) ?? null;
  const status = useGet(attachment.imageLoad.status$);
  const openAttachmentPreview = useOpenAttachmentPreview();
  const { filename, contentType } = attachment;
  const PlaceholderIcon = kind === "video" ? Video : Image;
  const label =
    kind === "video"
      ? attachmentOpenLabel(t, "video", filename)
      : t(
          ($) => {
            return $.artifacts.attachments.openImagePreview;
          },
          { filename },
        );

  return (
    <AttachmentMedia
      aria-label={label}
      video={kind === "video"}
      progress={progress}
      disabled={!preview || progress !== undefined}
      onClick={() => {
        if (!preview) {
          return;
        }
        const input = {
          url: preview.url,
          preview,
          filename,
          contentType,
          shareAvailable: false,
          splitViewAvailable: false,
        };
        openAttachmentPreview(
          kind === "video" ? { ...input, kind } : { ...input, kind },
        );
      }}
    >
      {status !== "loaded" && !progress && (
        <span
          data-testid={`composer-${kind}-preview-loading`}
          className="absolute inset-0 flex items-center justify-center text-muted-foreground"
        >
          {preview && status === "loading" ? (
            <Loader2 size={18} className="animate-spin" />
          ) : (
            <PlaceholderIcon size={20} />
          )}
        </span>
      )}
      {preview && (
        <ComposerMediaPreviewContent
          preview={preview}
          kind={kind}
          load={attachment.imageLoad}
          loaded={status === "loaded"}
          url={preview.url}
        />
      )}
    </AttachmentMedia>
  );
}

function FailedUpload({
  attachment,
  recovery,
  media,
  onRetry,
}: {
  attachment: ChatAttachment;
  recovery: NonNullable<ChatAttachment["recovery"]>;
  media: boolean;
  onRetry: () => void;
}) {
  const source = useLoadable(recovery.readable$);
  const { t } = useTranslation();
  const { filename } = attachment;
  if (
    source.state === "hasError" ||
    (source.state === "hasData" && !source.data)
  ) {
    return (
      <AttachmentError>
        {t(
          ($) => {
            return $.chat.attachments.unavailable;
          },
          { filename },
        )}
      </AttachmentError>
    );
  }
  return (
    <AttachmentRetry
      name={filename}
      label={t(($) => {
        return $.artifacts.actions.retry;
      })}
      media={media}
      onClick={onRetry}
      disabled={source.state === "loading"}
    />
  );
}

function ComposerAttachment({
  attachment,
  onRemove,
  onRetry,
}: {
  attachment: ChatAttachment;
  onRemove: () => void;
  onRetry: () => void;
}) {
  const { t } = useTranslation();
  const infoLoadable = useLoadable(attachment.fileInfo$);
  const uploadPercent = useGet(attachment.uploadPercent$);
  const { filename, contentType, recovery } = attachment;
  const uploading = infoLoadable.state === "loading";
  const failed = infoLoadable.state === "hasError";
  const kind = contentType.startsWith("image/")
    ? "image"
    : contentType.startsWith("video/")
      ? "video"
      : null;
  const progress = uploading
    ? {
        label: t(
          ($) => {
            return $.chat.attachments.loadingFile;
          },
          { filename },
        ),
        percent: uploadPercent,
      }
    : undefined;
  if (
    (failed && !recovery) ||
    (infoLoadable.state === "hasData" && infoLoadable.data === null)
  ) {
    return null;
  }
  return (
    <AttachmentTile>
      {failed && recovery ? (
        <FailedUpload
          attachment={attachment}
          recovery={recovery}
          media={kind !== null}
          onRetry={onRetry}
        />
      ) : kind ? (
        <ComposerMediaTile
          attachment={attachment}
          kind={kind}
          progress={progress}
        />
      ) : (
        <AttachmentFile
          name={filename}
          icon={
            <FilePreviewIcon
              filename={filename}
              contentType={contentType}
              size="sm"
              testId="composer-attachment-file-icon"
            />
          }
          detail={getFilePreviewIconMeta(filename, contentType).label}
          progress={progress}
        />
      )}
      <AttachmentRemove
        on={kind && !failed ? "media" : "file"}
        onClick={onRemove}
        aria-label={t(
          ($) => {
            return uploading
              ? $.artifacts.attachments.cancelUpload
              : $.artifacts.attachments.remove;
          },
          { filename },
        )}
      />
    </AttachmentTile>
  );
}

// ---------------------------------------------------------------------------
// ComposerAttachmentRow — the files a draft carries
// ---------------------------------------------------------------------------

export function ComposerAttachmentRow({
  attachments,
  compact,
  onRemove,
  onRetry,
}: {
  attachments: ChatAttachment[];
  compact: boolean;
  onRemove: (attachment: ChatAttachment) => void;
  onRetry: (attachment: ChatAttachment) => void;
}) {
  return (
    <AttachmentRow compact={compact}>
      {attachments.map((a) => {
        return (
          <ComposerAttachment
            key={a.key}
            attachment={a}
            onRetry={() => {
              return onRetry(a);
            }}
            onRemove={() => {
              return onRemove(a);
            }}
          />
        );
      })}
    </AttachmentRow>
  );
}
