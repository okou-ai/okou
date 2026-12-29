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
import { useArtifactImageNavigation } from "./artifact-image-navigation-region.tsx";
import { ArtifactLightboxFavoriteMenu } from "./artifact-deletion.tsx";
import { ArtifactPreviewActionGroup } from "./artifact-preview-action-group.tsx";
import {
  ArtifactPreviewCloseButton,
  ArtifactPreviewDialogFrame,
  DialogIconButton,
} from "./artifact-preview-dialog-frame.tsx";
import { Button, DialogBody, cn } from "@okouai/ui";
import { ProgressRing } from "@okouai/ui/components/ui/progress-ring";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  Columns2,
  Download,
  Image,
  Loader2,
  Maximize,
  Minimize,
  Play,
  RotateCw,
  Video,
  X,
} from "lucide-react";
import type { ChatAttachment } from "../../signals/okou-page/chat-draft";
import type { AttachmentPreviewSignals } from "../../signals/attachment-resource-url.ts";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { emptyPreviewItem$ } from "../../signals/chat-page/chat-artifact-preview.ts";
import { downloadAttachment$ } from "../../signals/attachment-download.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { rootSignal$ } from "../../signals/root-signal.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "../../signals/chat-page/chat-thread-panes.ts";
import { detach, Reason } from "../../signals/utils.ts";
import type { ImageLoadSignals } from "../../signals/image-load.ts";
import type { TextPreviewComputed } from "../../signals/text-preview.ts";
import {
  attachmentLightboxImageCanvasSignals,
  lightboxUrl$,
  lightboxDialogFullscreen$,
  openLightboxInSplitView$,
  toggleLightboxDialogFullscreen$,
  type AttachmentLightboxState,
} from "../../signals/okou-page/attachment-chips.ts";
import { FilePreviewIcon } from "./file-preview-icon.tsx";
import { attachmentFilenameFromUrl } from "./attachment-url.ts";
import {
  ArtifactActionSeparator,
  ArtifactDownloadMenu,
  ArtifactShareButton,
  artifactSidebarSyncTarget,
  type ArtifactImageNavigationActions,
} from "./artifact-actions.tsx";
import { artifactSupportsFullscreen } from "./artifact-display.ts";
import { ArtifactTitle, useArtifactTitle } from "./artifact-title.tsx";
import type { ZoomableImageCanvasSignals } from "../../signals/zoomable-image-canvas.ts";
import { IconTooltipButton } from "../components/icon-tooltip.tsx";
import { isOfficeFilePreview } from "./office-file-preview.ts";

type DocumentAttachmentPreviewKind =
  "markdown" | "text" | "json" | "csv" | "html" | "pdf";

function ArtifactDialogSplitViewButton({ onClick }: { onClick: () => void }) {
  const { t } = useTranslation();
  return (
    <DialogIconButton
      ariaLabel={t(($) => {
        return $.artifacts.actions.openSplitView;
      })}
      onClick={onClick}
    >
      <Columns2 size={18} />
    </DialogIconButton>
  );
}

function ArtifactDialogFullscreenButton({
  fullscreen,
  onClick,
}: {
  fullscreen: boolean;
  onClick: () => void;
}) {
  const { t } = useTranslation();
  return (
    <DialogIconButton
      ariaLabel={
        fullscreen
          ? t(($) => {
              return $.artifacts.actions.exitFullscreen;
            })
          : t(($) => {
              return $.artifacts.actions.enterFullscreen;
            })
      }
      onClick={onClick}
    >
      {fullscreen ? <Minimize size={18} /> : <Maximize size={18} />}
    </DialogIconButton>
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

function ArtifactPreviewDialog({
  preview,
}: {
  preview: AttachmentLightboxState;
}) {
  const leftThread = useGet(currentLeftThread$);
  const rightThread = useGet(currentRightThread$);
  const previewThreadId = preview.threadId;
  const previewThread =
    leftThread?.threadId === previewThreadId
      ? leftThread
      : rightThread?.threadId === previewThreadId
        ? rightThread
        : undefined;

  if (previewThread) {
    return (
      <ArtifactPreviewDialogThreadResolver
        key={previewThread.threadId}
        preview={preview}
        thread={previewThread}
      />
    );
  }

  return (
    <ArtifactPreviewDialogContent artifact={undefined} preview={preview} />
  );
}

function ArtifactPreviewDialogThreadResolver({
  preview,
  thread,
}: {
  preview: AttachmentLightboxState;
  thread: ChatPanelSignals;
}) {
  const detail = useLoadable(preview.artifactReads?.item$ ?? emptyPreviewItem$);
  const item = detail.state === "hasData" ? detail.data : undefined;
  const imageNavigationActions = useArtifactImageNavigation(
    thread.imageNavigation.lightbox,
  );
  return (
    <ArtifactPreviewDialogContent
      actionsPending={detail.state === "loading"}
      artifact={item?.file}
      imageNavigation={imageNavigationActions}
      preview={preview}
    />
  );
}

function ArtifactPreviewDialogActions({
  actionsPending,
  artifact,
  fullscreen,
  preview,
}: {
  actionsPending: boolean;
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
    <div className="flex shrink-0 items-center gap-1">
      <ArtifactPreviewActionGroup
        key={preview.url}
        metadataPending={actionsPending}
        shareAvailable={showShare}
        sharePending={share.state === "loading"}
        shareUrl={shareUrl}
        surface="dialog"
        url={preview.url}
      >
        {showShare && (
          <ArtifactShareButton
            surface="dialog"
            shareUrl={shareUrl}
            ariaLabel={t(($) => {
              return $.artifacts.actions.share;
            })}
            iconSize={18}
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
          iconSize={18}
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
        <ArtifactLightboxFavoriteMenu url={preview.url} />
        <ArtifactActionSeparator />
        {showSplitView && (
          <ArtifactDialogSplitViewButton onClick={openInSplitView} />
        )}
        {artifactSupportsFullscreen(preview.kind) && (
          <ArtifactDialogFullscreenButton
            fullscreen={fullscreen}
            onClick={() => {
              toggleLightboxDialogFullscreen();
            }}
          />
        )}
        {share.state === "hasData" && (
          <ArtifactWindowAction
            url={preview.url}
            publication={
              preview.artifactKind === "hosted-site" ||
              preview.artifactKind === "presentation-html"
            }
            shareUrl={shareUrl}
          />
        )}
      </ArtifactPreviewActionGroup>
      <ArtifactPreviewCloseButton />
    </div>
  );
}

function ArtifactPreviewDialogHeaderActions({
  actionsPending,
  artifact,
  preview,
}: {
  actionsPending: boolean;
  artifact: ChatThreadArtifactFile | undefined;
  preview: AttachmentLightboxState;
}) {
  const fullscreen = useGet(lightboxDialogFullscreen$);

  return (
    <ArtifactPreviewDialogActions
      actionsPending={actionsPending}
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

function ArtifactPreviewDialogContent({
  actionsPending = false,
  artifact,
  imageNavigation,
  preview,
}: {
  actionsPending?: boolean;
  artifact: ChatThreadArtifactFile | undefined;
  imageNavigation?: ArtifactImageNavigationActions;
  preview: AttachmentLightboxState;
}) {
  const { t } = useTranslation();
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
      <div
        className="relative flex min-h-0 flex-1 flex-col overflow-hidden text-foreground"
        data-testid="attachment-lightbox-panel"
      >
        <div className="flex h-14 shrink-0 items-center gap-2 border-b border-border/70 pl-4 pr-3">
          <div className="min-w-0 flex-1">
            <div className="truncate text-sm font-medium">
              <ArtifactTitle title={title} link={titleLink} />
            </div>
            <div className="truncate text-xs text-muted-foreground">
              {subtitle}
            </div>
          </div>
          <ArtifactPreviewDialogHeaderActions
            actionsPending={actionsPending}
            artifact={artifact}
            preview={preview}
          />
        </div>
        <DialogBody className="overflow-hidden bg-background">
          <ArtifactPreviewDialogBody
            artifact={artifact}
            imageNavigation={imageNavigation}
            preview={preview}
          />
        </DialogBody>
      </div>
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

// The 14px remove badge on a composer draft chip. Its `before` layer widens
// the hit area to 24px without growing the visible badge.
export const ATTACHMENT_REMOVE_BADGE_CLASS =
  "absolute -top-1 -right-1 flex h-3.5 w-3.5 items-center justify-center rounded-full bg-muted transition-colors before:absolute before:-inset-[5px] hover:bg-destructive hover:text-destructive-foreground";

// ---------------------------------------------------------------------------
// FileAttachmentChip — compact chip shown inside sent message bubbles
// ---------------------------------------------------------------------------

// Shared visual shape for file attachment chips. Keeps a fixed h-7 (28px)
// height regardless of upload state, with the filename always visible and
// truncated with an ellipsis past max-w-[240px].
export const FILE_CHIP_CLASSES =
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
  const open = useOpenAttachmentPreview();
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
      detach(
        download({ filename, url }, viewSignal),
        Reason.DomCallback,
        "attachment download",
      );
      return;
    }
    const input = {
      threadId,
      url,
      filename,
      preview,
      shareAvailable,
      splitViewAvailable,
    };
    open(
      isDocument ? { ...input, kind, text$ } : { ...input, kind, contentType },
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
    <button type="button" onClick={activate} {...props}>
      {body}
    </button>
  );
}

// ---------------------------------------------------------------------------
// AttachmentChip — chip shown in the composer before the message is sent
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
          "h-full w-full object-cover motion-safe:transition-opacity motion-safe:duration-150 motion-safe:ease-out",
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
        "h-full w-full object-cover motion-safe:transition-opacity motion-safe:duration-150 motion-safe:ease-out",
        !loaded && "opacity-0",
      )}
    />
  );
}

function ComposerMediaPreviewButton({
  preview,
  kind,
  filename,
  load,
  openPreview,
  url,
  uploading,
}: {
  preview: AttachmentPreviewSignals | null;
  kind: "image" | "video";
  filename: string;
  load: ImageLoadSignals;
  openPreview: (url: string, preview: AttachmentPreviewSignals) => void;
  url: string | undefined;
  uploading: boolean;
}) {
  const { t } = useTranslation();
  const status = useGet(load.status$);
  const PlaceholderIcon = kind === "video" ? Video : Image;
  const PreviewIcon = kind === "video" ? Play : Image;
  const label =
    kind === "video"
      ? attachmentOpenLabel(t, "video", filename)
      : t(
          ($) => {
            return $.artifacts.attachments.openImagePreview;
          },
          { filename },
        );

  if (!url || !preview) {
    return (
      <button
        type="button"
        disabled
        aria-label={label}
        aria-busy={uploading}
        className="group/image-preview relative h-9 w-9 overflow-hidden rounded-lg border border-foreground/10 transition-colors hover:border-foreground/25"
      >
        <PlaceholderIcon
          size={20}
          className="text-muted-foreground m-auto h-full"
        />
      </button>
    );
  }

  return (
    <button
      type="button"
      onClick={() => {
        openPreview(url, preview);
      }}
      aria-label={label}
      aria-busy={uploading}
      disabled={uploading}
      className="group/image-preview relative h-9 w-9 overflow-hidden rounded-lg border border-foreground/10 transition-colors hover:border-foreground/25"
    >
      {status !== "loaded" && (
        <span
          data-testid={`composer-${kind}-preview-loading`}
          className="absolute inset-0 flex items-center justify-center bg-muted/70 text-muted-foreground"
        >
          {status === "loading" ? (
            <Loader2 size={14} className="animate-spin" />
          ) : (
            <PlaceholderIcon size={16} />
          )}
        </span>
      )}
      <ComposerMediaPreviewContent
        preview={preview}
        kind={kind}
        load={load}
        loaded={status === "loaded"}
        url={url}
      />
      <span
        className={cn(
          "pointer-events-none absolute inset-0 flex items-center justify-center transition-colors group-hover/image-preview:bg-overlay/30",
          uploading ? "bg-overlay/30" : "bg-transparent",
        )}
      >
        {!uploading && (
          <PreviewIcon
            size={18}
            className={cn(
              "text-on-filled drop-shadow group-hover/image-preview:opacity-100",
              kind === "video" ? "opacity-80" : "opacity-0",
            )}
          />
        )}
      </span>
    </button>
  );
}

/** Upload progress, in the chip's top-left corner. */
function UploadProgressRing({
  filename,
  percent,
}: {
  filename: string;
  percent: number | null;
}) {
  const { t } = useTranslation();
  return (
    <ProgressRing
      label={t(
        ($) => {
          return $.chat.attachments.loadingFile;
        },
        { filename },
      )}
      percent={percent}
      className="absolute -top-1 -left-1 size-3.5 rounded-full bg-background p-0.5"
    />
  );
}

function FailedUpload({
  filename,
  recovery,
  onRetry,
}: {
  filename: string;
  recovery: NonNullable<ChatAttachment["recovery"]>;
  onRetry: () => void;
}) {
  const { t } = useTranslation();
  const source = useLoadable(recovery.readable$);
  if (
    source.state === "hasError" ||
    (source.state === "hasData" && !source.data)
  ) {
    return (
      <span className="text-xs text-destructive">
        {t(
          ($) => {
            return $.chat.attachments.unavailable;
          },
          { filename },
        )}
      </span>
    );
  }
  return (
    <Button
      variant="ghost"
      size="sm"
      type="button"
      className={cn(
        FILE_CHIP_CLASSES,
        "text-xs text-destructive hover:bg-muted",
      )}
      onClick={onRetry}
      disabled={source.state === "loading"}
    >
      <RotateCw className="size-3.5 shrink-0" />
      {t(($) => {
        return $.artifacts.actions.retry;
      })}
      <span className="truncate">{filename}</span>
    </Button>
  );
}

function AttachmentChip({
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
  const preview = useLastResolved(attachment.preview$) ?? null;
  const uploading = infoLoadable.state === "loading";
  const url = preview?.url;
  const openAttachmentPreview = useOpenAttachmentPreview();
  const isImage = attachment.contentType.startsWith("image/");
  const isVideo = attachment.contentType.startsWith("video/");
  if (
    (infoLoadable.state === "hasError" && !attachment.recovery) ||
    (infoLoadable.state === "hasData" && infoLoadable.data === null)
  ) {
    return null;
  }
  return (
    // A chip fades and scales in as it appears, whether just added or
    // restored with a draft.
    <div className="relative inline-flex items-center motion-safe:transition-[opacity,scale] motion-safe:duration-150 motion-safe:ease-out motion-safe:starting:scale-95 motion-safe:starting:opacity-0">
      {infoLoadable.state === "hasError" && attachment.recovery ? (
        <FailedUpload
          filename={attachment.filename}
          recovery={attachment.recovery}
          onRetry={onRetry}
        />
      ) : isImage || isVideo ? (
        <ComposerMediaPreviewButton
          preview={preview}
          kind={isVideo ? "video" : "image"}
          filename={attachment.filename}
          load={attachment.imageLoad}
          openPreview={(previewUrl, mediaPreview) => {
            const input = {
              url: previewUrl,
              preview: mediaPreview,
              filename: attachment.filename,
              contentType: attachment.contentType,
              shareAvailable: false,
              splitViewAvailable: false,
            };
            openAttachmentPreview(
              isVideo
                ? { ...input, kind: "video" }
                : { ...input, kind: "image" },
            );
          }}
          url={url}
          uploading={uploading}
        />
      ) : (
        <span className={FILE_CHIP_CLASSES}>
          <FileChipBody
            filename={attachment.filename}
            contentType={attachment.contentType}
            testId="composer-attachment-file-icon"
          />
        </span>
      )}
      {uploading && (
        <UploadProgressRing
          filename={attachment.filename}
          percent={uploadPercent}
        />
      )}
      <IconTooltipButton
        type="button"
        onClick={onRemove}
        className={ATTACHMENT_REMOVE_BADGE_CLASS}
        aria-label={
          uploading
            ? t(
                ($) => {
                  return $.artifacts.attachments.cancelUpload;
                },
                {
                  filename: attachment.filename,
                },
              )
            : t(
                ($) => {
                  return $.artifacts.attachments.remove;
                },
                {
                  filename: attachment.filename,
                },
              )
        }
      >
        <X size={9} />
      </IconTooltipButton>
    </div>
  );
}

// ---------------------------------------------------------------------------
// AttachmentChips — wrapper that renders a list of AttachmentChip items
// ---------------------------------------------------------------------------

export function AttachmentChips({
  attachments,
  onRemove,
  onRetry,
}: {
  attachments: ChatAttachment[];
  onRemove: (attachment: ChatAttachment) => void;
  onRetry: (attachment: ChatAttachment) => void;
}) {
  return (
    // 16px on top as well as at the start, matching the card corner.
    <div className="flex flex-wrap gap-2 px-4 pt-4 empty:hidden">
      {attachments.map((a) => {
        return (
          <AttachmentChip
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
    </div>
  );
}
