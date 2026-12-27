import {
  MediaQuoteButton,
  useChatMediaQuoteEnabled,
} from "./media-quote-button.tsx";
import { useAttachmentLink } from "./attachment-link.ts";
import type { TFunction } from "i18next";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { AttachmentPreviewSignals } from "../../signals/attachment-resource-url.ts";
import type { MouseEvent as ReactMouseEvent, ReactNode } from "react";
import { Download, Eye, FileMusic, Play, Video } from "lucide-react";
import {
  useGet,
  useLastResolved,
  useLastLoadable,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { TextPreviewComputed } from "../../signals/text-preview.ts";
import { emptyPreviewItem$ } from "../../signals/chat-page/chat-artifact-preview.ts";
import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import {
  lightboxUrl$,
  openAttachmentLightbox$,
} from "../../signals/okou-page/attachment-chips.ts";
import {
  classifyChatAttachment,
  contentTypeForBodyPreviewKind,
} from "../../signals/chat-page/parse-body-blocks.ts";
import {
  FilePreviewIcon,
  getFilePreviewAccentClass,
} from "./file-preview-icon.tsx";
import { publicAttachmentUrl } from "./attachment-url";
import { ArtifactThumbnailImage } from "./artifact-thumbnail.tsx";

interface ChatAttachmentDescriptor {
  filename: string;
  url: string;
  contentType?: string;
}

type DocumentPreviewKind = "markdown" | "text" | "json" | "csv" | "pdf";

type LabeledKind = DocumentPreviewKind | "html" | "audio" | "video";

function attachmentKindLabel(t: TFunction<"common">, kind: LabeledKind) {
  switch (kind) {
    case "markdown": {
      return t(($) => {
        return $.artifacts.preview.openKinds.markdown;
      });
    }
    case "text": {
      return t(($) => {
        return $.artifacts.preview.openKinds.text;
      });
    }
    case "csv": {
      return t(($) => {
        return $.artifacts.preview.openKinds.csv;
      });
    }
    case "json": {
      return t(($) => {
        return $.artifacts.preview.openKinds.json;
      });
    }
    case "audio": {
      return t(($) => {
        return $.artifacts.preview.openKinds.audio;
      });
    }
    case "video": {
      return t(($) => {
        return $.artifacts.preview.openKinds.video;
      });
    }
    case "pdf": {
      return t(($) => {
        return $.artifacts.preview.openKinds.pdf;
      });
    }
    case "html": {
      return t(($) => {
        return $.artifacts.preview.openKinds.html;
      });
    }
  }
}

export function attachmentOpenLabel(
  t: TFunction<"common">,
  kind: LabeledKind,
  filename: string,
) {
  return t(
    ($) => {
      return $.artifacts.preview.openKind;
    },
    { kind: attachmentKindLabel(t, kind), filename },
  );
}

/**
 * A preview opens in place only for the click that would otherwise navigate
 * this tab. A middle click or a held modifier asks the browser for a tab of
 * its own, and the link's own destination stays the answer to that.
 */
export function shouldUseNativeAnchorNavigation(
  event: ReactMouseEvent<HTMLAnchorElement>,
): boolean {
  return (
    event.defaultPrevented ||
    event.button !== 0 ||
    event.metaKey ||
    event.ctrlKey ||
    event.shiftKey ||
    event.altKey
  );
}

const MEDIA_PREVIEW_CARD_CLASS =
  "inline-flex w-[min(100%,400px)] overflow-hidden rounded-lg border border-foreground/10 bg-background text-left align-top text-foreground no-underline transition-[scale,border-color] duration-200";
const MEDIA_PREVIEW_CARD_HOVER_CLASS =
  "hover:scale-[1.015] hover:border-foreground/20";

function documentPreviewAccentClass(kind: DocumentPreviewKind) {
  if (kind === "markdown") {
    return "from-emerald-500/15 via-lime-500/10 to-background";
  }
  if (kind === "csv") {
    return "from-teal-500/15 via-emerald-500/10 to-background";
  }
  if (kind === "pdf") {
    return "from-rose-500/15 via-orange-500/10 to-background";
  }
  return "from-slate-500/15 via-cyan-500/10 to-background";
}

function AttachmentCardArtwork({
  accentClass,
  actionIcon,
  actionLabel,
  contentType,
  filename,
  iconTestId,
}: {
  accentClass: string;
  actionIcon: ReactNode;
  actionLabel: string;
  contentType?: string;
  filename: string;
  iconTestId: string;
}) {
  return (
    <div
      className={`relative flex aspect-[4/3] w-[144px] items-center justify-center overflow-hidden rounded-xl bg-gradient-to-br sm:w-[168px] ${accentClass}`}
    >
      <div className="absolute inset-0 bg-[radial-gradient(circle_at_top,rgba(255,255,255,0.45),transparent_55%)] dark:bg-[radial-gradient(circle_at_top,rgba(255,255,255,0.08),transparent_55%)]" />
      <div className="absolute inset-x-0 top-0 h-10 bg-gradient-to-b from-overlay/10 to-transparent" />
      <div className="relative flex h-16 w-16 items-center justify-center rounded-2xl border border-foreground/10 bg-background/90 shadow-sm transition-transform duration-200 group-hover/doc-preview:scale-105">
        <FilePreviewIcon
          filename={filename}
          contentType={contentType}
          testId={iconTestId}
        />
      </div>
      <div className="absolute right-2 top-2 inline-flex items-center gap-1 rounded-full bg-background/85 px-1.5 py-0.5 text-[9px] font-medium uppercase tracking-wide text-muted-foreground opacity-0 group-hover/doc-preview:opacity-100">
        {actionIcon}
        {actionLabel}
      </div>
      <div className="absolute inset-x-0 bottom-0 flex items-end justify-between gap-2 bg-gradient-to-t from-overlay/55 via-overlay/15 to-transparent px-2.5 py-2.5 text-on-filled opacity-0 group-hover/doc-preview:opacity-100">
        <div className="min-w-0">
          <div className="truncate text-xs font-medium">{filename}</div>
        </div>
      </div>
    </div>
  );
}

function AttachmentAnchorChip({
  filename,
  url,
  kind,
  preview,
  text$,
  threadId,
}: {
  filename: string;
  url: string;
  kind: DocumentPreviewKind;
  preview: AttachmentPreviewSignals;
  text$?: TextPreviewComputed;
  threadId: string;
}) {
  const viewSignal = useViewSignal();
  const { t } = useTranslation();
  const publicUrl = publicAttachmentUrl(url);
  const openDocument = useSet(openAttachmentLightbox$);
  return (
    <a
      data-markdown-ui
      href={publicUrl}
      data-testid={`attachment-preview-${kind}`}
      onClick={(event) => {
        if (shouldUseNativeAnchorNavigation(event)) {
          return;
        }
        event.preventDefault();
        openDocument(
          {
            kind,
            url,
            filename,
            preview,
            threadId,
            ...(text$ ? { text$ } : {}),
          },
          viewSignal,
        );
      }}
      aria-label={attachmentOpenLabel(t, kind, filename)}
      className="group/doc-preview inline-flex w-fit self-start align-top text-left no-underline"
    >
      <AttachmentCardArtwork
        accentClass={documentPreviewAccentClass(kind)}
        actionIcon={<Eye size={10} />}
        actionLabel={t(($) => {
          return $.artifacts.preview.badge;
        })}
        contentType={contentTypeForBodyPreviewKind(kind)}
        filename={filename}
        iconTestId={`attachment-preview-${kind}-icon`}
      />
    </a>
  );
}

function titleCaseSiteSlug(slug: string): string {
  return slug
    .split(/[-_\s]+/)
    .filter(Boolean)
    .map((part) => {
      return `${part.slice(0, 1).toUpperCase()}${part.slice(1)}`;
    })
    .join(" ");
}

export function fallbackHtmlPreviewTitle(
  filename: string,
  url: string,
): string {
  if (filename !== url) {
    return filename;
  }
  if (!URL.canParse(url)) {
    return filename;
  }
  const hostname = new URL(url).hostname;
  const subdomain = hostname.split(".")[0];
  if (!subdomain) {
    return filename;
  }
  const slug = subdomain.replace(/-[a-f0-9]{8}$/i, "");
  return titleCaseSiteSlug(slug) || filename;
}

/**
 * The site card's frame. A public conversation renders the same card from
 * Markdown without any artifact signals behind it, so the shell takes a plain
 * destination and its framed content.
 */
export function SitePreviewCard({
  actions,
  ariaLabel,
  children,
  href,
  onClick,
  openInNewTab = false,
  testId,
  title,
}: {
  readonly actions?: ReactNode;
  readonly ariaLabel?: string;
  readonly children: ReactNode;
  readonly href: string;
  readonly onClick?: (event: ReactMouseEvent<HTMLAnchorElement>) => void;
  readonly openInNewTab?: boolean;
  readonly testId: string;
  readonly title: string;
}) {
  const card = (
    <a
      data-markdown-ui
      href={href}
      data-testid={testId}
      onClick={onClick}
      aria-label={ariaLabel}
      {...(openInNewTab
        ? { target: "_blank", rel: "noopener noreferrer" }
        : {})}
      className={
        actions
          ? `group/site-preview w-full flex-col ${MEDIA_PREVIEW_CARD_CLASS} group-hover/quote:border-foreground/20`
          : `group/site-preview flex-col ${MEDIA_PREVIEW_CARD_CLASS} ${MEDIA_PREVIEW_CARD_HOVER_CLASS}`
      }
    >
      <div className="flex min-h-10 items-center border-b border-border/60 bg-background/95 px-3 py-2">
        {/* The card is a card, not a link: Markdown's anchor color reaches the
            title through the enclosing <a> unless the title states its own. */}
        <span
          className={
            actions
              ? "min-w-0 flex-1 truncate pr-9 text-sm font-medium text-foreground"
              : "min-w-0 flex-1 truncate text-sm font-medium text-foreground"
          }
        >
          {title}
        </span>
      </div>
      <div className="relative aspect-[16/10] overflow-hidden bg-muted/30">
        {children}
      </div>
    </a>
  );
  if (!actions) {
    return card;
  }
  return (
    <span className="group/quote relative inline-flex w-[min(100%,400px)] align-top transition-[scale] duration-200 hover:scale-[1.015]">
      {card}
      {actions}
    </span>
  );
}

/** The site itself, scaled down to fill a card's frame. */
export function SitePreviewViewport({
  src,
  title,
}: {
  readonly src: string;
  readonly title: string;
}) {
  const { t } = useTranslation();
  return (
    <div
      data-testid="attachment-preview-html-viewport"
      className="pointer-events-none absolute left-0 top-0 h-[400%] w-[400%] origin-top-left scale-[0.25]"
    >
      <iframe
        src={src}
        title={t(
          ($) => {
            return $.artifacts.preview.dialogLabel;
          },
          { filename: title },
        )}
        sandbox="allow-same-origin allow-scripts"
        tabIndex={-1}
        loading="lazy"
        scrolling="no"
        className="pointer-events-none h-full w-full border-0 bg-background"
      />
    </div>
  );
}

function SitePreviewPlaceholder({ title }: { readonly title: string }) {
  return (
    <div
      data-testid="attachment-preview-site-placeholder"
      className="absolute inset-0 flex items-center justify-center bg-muted/30"
    >
      <FilePreviewIcon
        filename={title}
        contentType="text/html"
        testId="attachment-preview-site-icon"
      />
    </div>
  );
}

function HtmlSitePreviewCard({
  preview,
  filename,
  threadId,
  url,
}: {
  preview: ArtifactSignals;
  filename: string;
  threadId: string;
  url: string;
}) {
  const viewSignal = useViewSignal();
  const { t } = useTranslation();
  const publicUrl = publicAttachmentUrl(url);
  const openDocument = useSet(openAttachmentLightbox$);
  const mediaQuoteEnabled = useChatMediaQuoteEnabled();
  const previewImageUrl = useLastResolved(preview.previewImageUrl$);
  const title = fallbackHtmlPreviewTitle(filename, url);

  return (
    <SitePreviewCard
      actions={
        mediaQuoteEnabled ? (
          <MediaQuoteButton
            threadId={threadId}
            kind="site"
            label={title}
            url={publicUrl}
            thumbnail={previewImageUrl ?? undefined}
          />
        ) : undefined
      }
      href={publicUrl}
      testId="attachment-preview-html"
      onClick={(event) => {
        if (shouldUseNativeAnchorNavigation(event)) {
          return;
        }
        event.preventDefault();
        openDocument(
          { kind: "html", url, filename, preview, threadId },
          viewSignal,
        );
      }}
      ariaLabel={attachmentOpenLabel(t, "html", filename)}
      title={title}
    >
      <SitePreviewContent signals={preview} title={title} />
    </SitePreviewCard>
  );
}

/** Shared visual content; the enclosing surface owns navigation and actions. */
export function SitePreviewContent({
  signals,
  title,
  unavailable,
}: {
  signals: ArtifactSignals;
  title: string;
  unavailable?: ReactNode;
}) {
  // Resolve the publication ID for live updates independently of the cover.
  // A screenshot from the preview grant can render even if metadata fails.
  useLoadable(signals.artifactReads?.detail$ ?? emptyPreviewItem$);
  const image = useLastLoadable(signals.previewImageUrl$);
  if (unavailable) {
    return unavailable;
  }
  if (image.state === "loading") {
    return (
      <span
        className="absolute inset-0 bg-muted/30"
        data-testid="attachment-preview-thumbnail-pending"
      />
    );
  }
  const viewport = (
    <HtmlSitePreviewViewport
      resourceUrl$={signals.resourceUrl$}
      title={title}
    />
  );
  return image.state === "hasData" && image.data ? (
    <ArtifactThumbnailImage
      src={image.data}
      load={signals.previewImageLoad}
      testId="attachment-preview-thumbnail"
      className="absolute inset-0 h-full w-full object-cover"
      fallback={viewport}
    />
  ) : (
    viewport
  );
}

function HtmlSitePreviewViewport({
  resourceUrl$,
  title,
}: {
  resourceUrl$: AttachmentPreviewSignals["resourceUrl$"];
  title: string;
}) {
  const resourceUrl = useLoadable(resourceUrl$);
  return resourceUrl.state === "hasData" ? (
    <SitePreviewViewport src={resourceUrl.data} title={title} />
  ) : (
    <SitePreviewPlaceholder title={title} />
  );
}

function FileThumbnailPreview({
  url,
  onPreview,
  previewSupported = true,
  filename,
  contentType,
}: {
  url: string;
  onPreview: () => void;
  previewSupported?: boolean;
  filename: string;
  contentType?: string;
}) {
  const { t } = useTranslation();
  const accentClass = getFilePreviewAccentClass(filename, contentType);

  const download = useAttachmentLink(
    previewSupported ? null : { url, filename, contentType },
  );
  const props = {
    "data-testid": "attachment-preview-file",
    "aria-label": previewSupported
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
        ),
    className:
      "group/doc-preview inline-flex w-fit self-start align-top text-left",
  };
  const artwork = (
    <AttachmentCardArtwork
      accentClass={accentClass}
      actionIcon={previewSupported ? <Eye size={10} /> : <Download size={10} />}
      actionLabel={
        previewSupported
          ? t(($) => {
              return $.artifacts.preview.badge;
            })
          : t(($) => {
              return $.artifacts.actions.download;
            })
      }
      contentType={contentType}
      filename={filename}
      iconTestId="attachment-preview-file-icon"
    />
  );
  return download ? (
    <a
      {...props}
      href={download.href}
      target="_blank"
      rel="noopener noreferrer"
      onClick={download.onClick}
    >
      {artwork}
    </a>
  ) : (
    <button {...props} type="button" onClick={onPreview}>
      {artwork}
    </button>
  );
}

function AudioPreview({
  contentType,
  filename,
  preview,
  threadId,
  url,
}: {
  contentType?: string;
  filename: string;
  preview: AttachmentPreviewSignals;
  threadId: string;
  url: string;
}) {
  const viewSignal = useViewSignal();
  const { t } = useTranslation();
  const openAudioLightbox = useSet(openAttachmentLightbox$);
  const lightboxOpen = useGet(lightboxUrl$) !== null;
  const accentClass = getFilePreviewAccentClass(
    filename,
    contentType ?? "audio/mpeg",
  );

  return (
    <button
      type="button"
      onClick={() => {
        openAudioLightbox(
          { kind: "audio", url, filename, contentType, preview, threadId },
          viewSignal,
        );
      }}
      disabled={lightboxOpen}
      aria-label={attachmentOpenLabel(t, "audio", filename)}
      data-testid="attachment-preview-audio"
      className={`${lightboxOpen ? "" : "group/doc-preview"} inline-flex w-fit self-start align-top text-left disabled:pointer-events-none`}
    >
      <AttachmentCardArtwork
        accentClass={accentClass}
        actionIcon={<FileMusic size={10} />}
        actionLabel={t(($) => {
          return $.artifacts.preview.badge;
        })}
        contentType={contentType ?? "audio/mpeg"}
        filename={filename}
        iconTestId="attachment-preview-audio-icon"
      />
    </button>
  );
}

function VideoThumbnailPreview({
  contentType,
  filename,
  preview,
  threadId,
  url,
}: {
  contentType?: string;
  filename: string;
  preview: AttachmentPreviewSignals;
  threadId: string;
  url: string;
}) {
  const viewSignal = useViewSignal();
  const { t } = useTranslation();
  const openVideoLightbox = useSet(openAttachmentLightbox$);
  const lightboxOpen = useGet(lightboxUrl$) !== null;
  const videoUrl = useLastResolved(preview.resourceUrl$);

  return (
    <button
      type="button"
      onClick={() => {
        openVideoLightbox(
          { kind: "video", url, filename, contentType, preview, threadId },
          viewSignal,
        );
      }}
      disabled={lightboxOpen}
      aria-label={attachmentOpenLabel(t, "video", filename)}
      data-testid="attachment-preview-video"
      className={`${
        lightboxOpen
          ? ""
          : `group/video-preview ${MEDIA_PREVIEW_CARD_HOVER_CLASS}`
      } ${MEDIA_PREVIEW_CARD_CLASS} self-start disabled:pointer-events-none`}
    >
      <div className="relative flex aspect-[16/10] w-full items-center justify-center overflow-hidden bg-overlay">
        <div className="absolute inset-0 flex items-center justify-center bg-gradient-to-br from-slate-900 via-slate-800 to-stone-900 text-on-filled">
          <span className="flex h-14 w-14 items-center justify-center rounded-2xl border border-on-filled/15 bg-on-filled/10">
            <FilePreviewIcon
              filename={filename}
              contentType={contentType ?? "video/mp4"}
              testId="attachment-preview-video-icon"
            />
          </span>
        </div>
        <video
          src={videoUrl}
          preload="metadata"
          muted
          playsInline
          aria-hidden="true"
          className="relative z-10 block h-full w-full bg-transparent object-cover opacity-90"
        />
        <div className="absolute inset-0 z-20 bg-overlay/15 transition-colors group-hover/video-preview:bg-overlay/35" />
        <span className="absolute inset-0 z-30 flex items-center justify-center">
          <span className="flex h-11 w-11 items-center justify-center rounded-full bg-overlay/55 text-on-filled shadow-lg transition-transform group-hover/video-preview:scale-105">
            <Play size={20} />
          </span>
        </span>
        <div className="absolute right-2 top-2 z-30 inline-flex items-center gap-1 rounded-full bg-background/85 px-1.5 py-0.5 text-[9px] font-medium uppercase tracking-wide text-muted-foreground opacity-0 group-hover/video-preview:opacity-100">
          <Video size={10} />
          {t(($) => {
            return $.artifacts.preview.badge;
          })}
        </div>
        <div className="absolute inset-x-0 bottom-0 z-30 flex items-end justify-between gap-2 bg-gradient-to-t from-overlay/65 via-overlay/20 to-transparent px-2.5 py-2.5 text-on-filled opacity-0 group-hover/video-preview:opacity-100">
          <div className="min-w-0">
            <div className="truncate text-xs font-medium">{filename}</div>
          </div>
        </div>
      </div>
    </button>
  );
}

export function AttachmentPreview({
  preview,
  attachment,
  onPreviewFile,
  previewSupported,
  text$,
  threadId,
}: {
  preview: ArtifactSignals;
  attachment: ChatAttachmentDescriptor;
  onPreviewFile: () => void;
  previewSupported?: boolean;
  text$?: TextPreviewComputed;
  threadId: string;
}) {
  const kind = classifyChatAttachment(attachment);

  switch (kind) {
    case "markdown":
    case "text":
    case "json":
    case "csv":
    case "pdf": {
      return (
        <AttachmentAnchorChip
          preview={preview}
          filename={attachment.filename}
          url={attachment.url}
          kind={kind}
          text$={text$}
          threadId={threadId}
        />
      );
    }
    case "html": {
      return (
        <HtmlSitePreviewCard
          preview={preview}
          filename={attachment.filename}
          url={attachment.url}
          threadId={threadId}
        />
      );
    }
    case "audio": {
      return (
        <AudioPreview
          contentType={attachment.contentType}
          filename={attachment.filename}
          preview={preview}
          threadId={threadId}
          url={attachment.url}
        />
      );
    }
    case "video": {
      return (
        <VideoThumbnailPreview
          contentType={attachment.contentType}
          filename={attachment.filename}
          preview={preview}
          threadId={threadId}
          url={attachment.url}
        />
      );
    }
    case "file": {
      return (
        <FileThumbnailPreview
          url={attachment.url}
          filename={attachment.filename}
          contentType={attachment.contentType}
          onPreview={onPreviewFile}
          previewSupported={previewSupported}
        />
      );
    }
    default: {
      return null;
    }
  }
}
