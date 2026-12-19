import { useAttachmentLink } from "./attachment-link.ts";
import type { ComponentProps, ReactElement } from "react";
import { Check, Download, ExternalLink, Eye, Link2 } from "lucide-react";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  HoverCard,
  HoverCardContent,
  HoverCardTrigger,
  Skeleton,
  buttonVariants,
  cn,
} from "@okouai/ui";
import type { MarkdownCardRef } from "../../signals/chat-page/markdown-card-ref.ts";
import {
  emptyPreviewItem$,
  type ChatArtifactPreviewItem,
} from "../../signals/chat-page/chat-artifact-preview.ts";
import { isShareableArtifactReference } from "../../signals/artifact-sharing.ts";
import {
  activeArtifactHoverCardKey$,
  closeArtifactHoverCard$,
  copiedArtifactHoverCardUrl$,
  copyArtifactHoverCardLink$,
  openArtifactHoverCard$,
  setArtifactHoverCardSubmenuOpen$,
} from "../../signals/artifact-hover-card.ts";
import { downloadAttachment$ } from "../../signals/attachment-download.ts";
import { attachmentThumbnailUrl } from "../../signals/attachment-resource-url.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../../signals/hosted-site-url-changes.ts";
import {
  byteFormats$,
  monthDayTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { openMarkdownArtifact$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { captureArtifactAction } from "../../lib/posthog.ts";
import {
  ArtifactDownloadMenu,
  ArtifactShareButton,
  artifactSidebarSyncTarget,
} from "./artifact-actions.tsx";
import {
  artifactCompactSubtitle,
  artifactFallbackSubtitle,
  type ArtifactSubtitleFormats,
} from "./artifact-display.ts";
import { publicAttachmentUrl } from "./attachment-url.ts";
import { FilePreviewIcon } from "./file-preview-icon.tsx";
import { isOfficeFilePreview } from "./office-file-preview.ts";

type ArtifactMarkdownCard = Extract<MarkdownCardRef, { kind: "artifact" }>;

function resolveCopyTarget(
  url: string,
  shareUrl: string | null | undefined,
  urlChanges: Readonly<Record<string, string>>,
): string | null {
  if (shareUrl) {
    return new URL(
      currentHostedSiteUrl(shareUrl, urlChanges),
      window.location.origin,
    ).href;
  }
  if (isShareableArtifactReference(url)) {
    return new URL(publicAttachmentUrl(url), window.location.origin).href;
  }
  return null;
}

// 2x Retina target for the w-[304px] aspect-[16/10] hover-card preview.
const HOVER_CARD_THUMBNAIL_SIZE = { width: 640, height: 400 } as const;

function ArtifactHoverCardImageThumbnail({
  card,
  title,
  onOpenPreview,
}: {
  readonly card: ArtifactMarkdownCard;
  readonly title: string;
  readonly onOpenPreview: () => void;
}) {
  const { t } = useTranslation();
  const thumbnail = useLoadable(card.signals.thumbnailSource$);
  if (thumbnail.state === "hasError") {
    return null;
  }
  return (
    <button
      type="button"
      onClick={onOpenPreview}
      aria-label={t(
        ($) => {
          return $.chat.attachments.previewFile;
        },
        { filename: title },
      )}
      data-testid="artifact-hover-card-thumbnail"
      className="relative m-1 mb-0 block aspect-[16/10] overflow-hidden rounded-lg bg-nested-fill text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
    >
      {thumbnail.state === "hasData" && (
        <img
          src={attachmentThumbnailUrl(
            thumbnail.data,
            HOVER_CARD_THUMBNAIL_SIZE,
          )}
          alt={title}
          className="peer absolute inset-0 h-full w-full object-contain opacity-0 data-[loaded=true]:opacity-100 motion-safe:transition-opacity motion-safe:duration-150 motion-safe:ease-out"
          onLoad={(event) => {
            event.currentTarget.dataset.loaded = "true";
          }}
          onError={(event) => {
            // Stop the skeleton; the browser's broken-image state takes over.
            event.currentTarget.dataset.loaded = "true";
          }}
        />
      )}
      {/* Kept until the image has decoded, so the preview never goes blank. */}
      <Skeleton className="absolute inset-0 rounded-none peer-data-[loaded=true]:hidden" />
    </button>
  );
}

// The identity row is inset to the action row below it: the icon tile or title
// starts on the primary action's glyph and the title ends on the last icon's
// glyph, so the card has one left and one right edge.
function ArtifactHoverCardHeader({
  filename,
  title,
  subtitle,
  contentType,
  showIcon,
}: {
  readonly filename: string;
  readonly title: string;
  readonly subtitle: string | null;
  readonly contentType?: string;
  readonly showIcon: boolean;
}) {
  return (
    <div
      className={cn(
        "flex items-center gap-2.5 pl-3.5 pr-2.5",
        showIcon ? "pb-1.5 pt-3" : "pb-1 pt-2.5",
      )}
    >
      {showIcon && (
        <span className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-nested-fill">
          <FilePreviewIcon
            filename={filename}
            contentType={contentType}
            size="sm"
          />
        </span>
      )}
      <div className="min-w-0 flex-1">
        <div className="truncate text-sm font-medium text-foreground">
          {title}
        </div>
        {subtitle === null ? (
          <div
            data-testid="artifact-hover-card-subtitle-pending"
            className="flex h-4 items-center"
          >
            <Skeleton className="h-2.5 w-28 rounded-full" />
          </div>
        ) : (
          subtitle && (
            <div className="truncate text-xs text-muted-foreground">
              {subtitle}
            </div>
          )
        )}
      </div>
    </div>
  );
}

function ArtifactHoverCardPrimaryAction({
  kind,
  previewable,
  externalHref,
  onClose,
  onOpenPreview,
  onDirectDownload,
  download,
}: {
  readonly kind: ArtifactMarkdownCard["signals"]["kind"];
  readonly previewable: boolean;
  readonly externalHref: string;
  readonly onClose: () => void;
  readonly onOpenPreview: () => void;
  readonly download: ReturnType<typeof useAttachmentLink>;
  readonly onDirectDownload: () => void;
}) {
  const { t } = useTranslation();
  if (kind === "html") {
    return (
      <a
        href={externalHref}
        target="_blank"
        rel="noopener noreferrer"
        onClick={onClose}
        className={buttonVariants({ variant: "quiet", size: "xs" })}
      >
        <ExternalLink size={16} />
        {t(($) => {
          return $.artifacts.actions.openNewTab;
        })}
      </a>
    );
  }
  if (previewable) {
    return (
      <Button type="button" variant="quiet" size="xs" onClick={onOpenPreview}>
        <Eye size={16} />
        {t(($) => {
          return $.artifacts.preview.badge;
        })}
      </Button>
    );
  }
  if (download) {
    return (
      <a
        href={download.href}
        target="_blank"
        rel="noopener noreferrer"
        onClick={(event) => {
          download.onClick(event);
          onClose();
        }}
        className={buttonVariants({ variant: "quiet", size: "xs" })}
      >
        <Download size={16} />
        {t(($) => {
          return $.artifacts.actions.download;
        })}
      </a>
    );
  }
  return (
    <Button type="button" variant="quiet" size="xs" onClick={onDirectDownload}>
      <Download size={16} />
      {t(($) => {
        return $.artifacts.actions.download;
      })}
    </Button>
  );
}

function ArtifactHoverCardCopyButton({
  copyTarget,
}: {
  readonly copyTarget: string;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const copyLink = useSet(copyArtifactHoverCardLink$);
  const copiedUrl = useGet(copiedArtifactHoverCardUrl$);
  const copied = copiedUrl === copyTarget;
  const label = copied
    ? t(($) => {
        return $.artifacts.sharing.copied;
      })
    : t(($) => {
        return $.artifacts.sharing.copyLink;
      });
  return (
    <Button
      showTooltip
      tooltipSide="bottom"
      type="button"
      variant="quiet"
      size="icon-xs"
      aria-label={label}
      onClick={() => {
        detach(
          copyLink(copyTarget, pageSignal),
          Reason.DomCallback,
          "artifact hover card copy link",
        );
      }}
    >
      {copied ? <Check size={16} /> : <Link2 size={16} />}
    </Button>
  );
}

// Icon-only actions at 28px, one height with the primary action beside them.
function ArtifactHoverCardTrailingActions({
  copyTarget,
  shareUrl,
  url,
  artifactKind,
  contentType,
  previewKind,
  filename,
  syncTarget,
}: {
  readonly copyTarget: string | null;
  readonly shareUrl: string | null | undefined;
  readonly url: string;
  readonly artifactKind: ComponentProps<
    typeof ArtifactDownloadMenu
  >["artifactKind"];
  readonly contentType: string | undefined;
  readonly previewKind: ArtifactMarkdownCard["signals"]["kind"];
  readonly filename: string;
  readonly syncTarget: ComponentProps<
    typeof ArtifactDownloadMenu
  >["syncTarget"];
}) {
  const { t } = useTranslation();
  const setSubmenuOpen = useSet(setArtifactHoverCardSubmenuOpen$);
  return (
    <div className="flex shrink-0 items-center">
      {copyTarget !== null && (
        <ArtifactHoverCardCopyButton copyTarget={copyTarget} />
      )}
      <ArtifactShareButton
        surface="hover-card"
        className="size-7"
        shareUrl={shareUrl}
        url={url}
        ariaLabel={t(($) => {
          return $.artifacts.actions.shareArtifact;
        })}
        onOpenChange={(open) => {
          setSubmenuOpen("share", open);
        }}
      />
      <ArtifactDownloadMenu
        surface="hover_card"
        className="size-7"
        ariaLabel={t(($) => {
          return $.artifacts.actions.downloadArtifact;
        })}
        artifactKind={artifactKind}
        contentType={contentType}
        previewKind={previewKind}
        filename={filename}
        syncTarget={syncTarget}
        url={url}
        onOpenChange={(open) => {
          setSubmenuOpen("download", open);
        }}
      />
    </div>
  );
}

/**
 * Before metadata arrives the descriptor only knows the storage name, so the
 * card names the artifact the way the message already does and holds the
 * subtitle as a skeleton (`null`).
 */
function hoverCardIdentity({
  kind,
  item,
  filename,
  label,
  loading,
  formats,
}: {
  readonly kind: ArtifactMarkdownCard["signals"]["kind"];
  readonly item: ChatArtifactPreviewItem | undefined;
  readonly filename: string;
  readonly label: string | undefined;
  readonly loading: boolean;
  readonly formats: ArtifactSubtitleFormats;
}): { readonly title: string; readonly subtitle: string | null } {
  if (item) {
    return {
      title: item.file.title ?? filename,
      subtitle: artifactCompactSubtitle(kind, item.file, formats),
    };
  }
  return {
    title: label ?? filename,
    subtitle: loading ? null : artifactFallbackSubtitle(kind, filename),
  };
}

function ArtifactLinkHoverCardBody({
  card,
  hoverCardKey,
  label,
}: {
  readonly card: ArtifactMarkdownCard;
  readonly hoverCardKey: string;
  readonly label?: string;
}) {
  const pageSignal = useGet(pageSignal$);
  const openArtifact = useSet(openMarkdownArtifact$);
  const closeHoverCard = useSet(closeArtifactHoverCard$);
  const downloadAttachment = useSet(downloadAttachment$);
  const urlChanges = useGet(hostedSiteUrlChanges$);
  const byteFormats = useGet(byteFormats$);
  const generatedTimeFormat = useGet(monthDayTimeFormat$);

  const { signals, threadId } = card;
  const display = useLastResolved(signals.descriptor$) ?? signals;
  const itemLoadable = useLoadable(
    signals.artifactReads?.item$ ?? emptyPreviewItem$,
  );
  const item = itemLoadable.state === "hasData" ? itemLoadable.data : undefined;
  const shareUrl = useLastResolved(signals.shareUrl$);

  const filename = item?.file.filename ?? display.filename;
  const { title, subtitle } = hoverCardIdentity({
    kind: display.kind,
    item,
    filename,
    label,
    loading: itemLoadable.state === "loading",
    formats: { bytes: byteFormats, generatedTime: generatedTimeFormat },
  });
  const contentType = item?.file.contentType ?? display.contentType;
  const artifactKind = item?.file.artifactKind;
  const syncTarget = item
    ? artifactSidebarSyncTarget({ threadId, file: item.file })
    : undefined;
  const previewable = display.kind !== "file" || isOfficeFilePreview(filename);
  const download = useAttachmentLink(
    previewable ? null : { url: signals.url, filename, contentType },
    "hover_card",
  );
  const copyTarget =
    download?.href ?? resolveCopyTarget(signals.url, shareUrl, urlChanges);

  const handleOpenPreview = () => {
    closeHoverCard(hoverCardKey);
    // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
    detach(openArtifact(card, pageSignal), Reason.DomCallback);
  };

  const handleDirectDownload = () => {
    closeHoverCard(hoverCardKey);
    captureArtifactAction({
      action: "download",
      surface: "hover_card",
      artifact_type: artifactDownloadType({
        filename,
        contentType,
        artifactKind,
        previewKind: display.kind,
      }),
    });
    detach(
      // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
      downloadAttachment({ filename, url: signals.url }, pageSignal),
      Reason.DomCallback,
      "artifact hover card download",
    );
  };

  const showImageThumbnail = display.kind === "image";

  return (
    <div data-testid="artifact-link-hover-card" className="flex flex-col">
      {showImageThumbnail && (
        <ArtifactHoverCardImageThumbnail
          card={card}
          title={title}
          onOpenPreview={handleOpenPreview}
        />
      )}
      <ArtifactHoverCardHeader
        filename={filename}
        title={title}
        subtitle={subtitle}
        contentType={contentType}
        showIcon={!showImageThumbnail}
      />
      <div className="flex items-center justify-between gap-1 p-1">
        <ArtifactHoverCardPrimaryAction
          kind={display.kind}
          previewable={previewable}
          externalHref={currentHostedSiteUrl(
            publicAttachmentUrl(signals.url),
            urlChanges,
          )}
          onClose={() => {
            closeHoverCard(hoverCardKey);
          }}
          onOpenPreview={handleOpenPreview}
          download={download}
          onDirectDownload={handleDirectDownload}
        />
        <ArtifactHoverCardTrailingActions
          copyTarget={copyTarget}
          shareUrl={shareUrl}
          url={signals.url}
          artifactKind={artifactKind}
          contentType={contentType}
          previewKind={display.kind}
          filename={filename}
          syncTarget={syncTarget}
        />
      </div>
    </div>
  );
}

export function ArtifactLinkHoverCard({
  card,
  hoverCardKey,
  label,
  trigger,
}: {
  readonly card: ArtifactMarkdownCard;
  readonly hoverCardKey: string;
  /** The link's own text in the message. */
  readonly label?: string;
  readonly trigger: ReactElement;
}) {
  const pageSignal = useGet(pageSignal$);
  const activeKey = useGet(activeArtifactHoverCardKey$);
  const openHoverCard = useSet(openArtifactHoverCard$);
  const closeHoverCard = useSet(closeArtifactHoverCard$);
  const isOpen = activeKey === hoverCardKey;

  return (
    <HoverCard
      open={isOpen}
      onOpenChange={(nextOpen, details) => {
        if (nextOpen) {
          openHoverCard(
            {
              key: hoverCardKey,
              url: card.signals.url,
              artifactShareIdentity$: card.signals.artifactShareIdentity$,
            },
            pageSignal,
          );
        } else {
          closeHoverCard(hoverCardKey, details.reason);
        }
      }}
    >
      <HoverCardTrigger render={trigger} />
      <HoverCardContent
        side="top"
        align="start"
        sideOffset={8}
        className="w-[304px] p-0"
      >
        {isOpen && (
          <ArtifactLinkHoverCardBody
            card={card}
            hoverCardKey={hoverCardKey}
            label={label}
          />
        )}
      </HoverCardContent>
    </HoverCard>
  );
}
