import type { ReactElement } from "react";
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
import { emptyPreviewItem$ } from "../../signals/chat-page/chat-artifact-preview.ts";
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
  artifactFallbackSubtitle,
  artifactTitleSubtitle,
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
      className="block aspect-[16/10] w-full overflow-hidden rounded-t-xl border-b border-border/60 bg-muted/30 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
    >
      {thumbnail.state === "hasData" ? (
        <img
          src={attachmentThumbnailUrl(
            thumbnail.data,
            HOVER_CARD_THUMBNAIL_SIZE,
          )}
          alt={title}
          className="block h-full w-full object-cover"
        />
      ) : (
        <Skeleton className="h-full w-full rounded-none" />
      )}
    </button>
  );
}

function ArtifactHoverCardHeader({
  filename,
  title,
  subtitle,
  contentType,
  showIcon,
}: {
  readonly filename: string;
  readonly title: string;
  readonly subtitle: string;
  readonly contentType?: string;
  readonly showIcon: boolean;
}) {
  return (
    <div className="flex items-center gap-2.5 px-3 py-2.5">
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
        {subtitle && (
          <div className="truncate text-xs text-muted-foreground">
            {subtitle}
          </div>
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
}: {
  readonly kind: ArtifactMarkdownCard["signals"]["kind"];
  readonly previewable: boolean;
  readonly externalHref: string;
  readonly onClose: () => void;
  readonly onOpenPreview: () => void;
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
        className={cn(
          buttonVariants({ variant: "quiet", size: "sm" }),
          "h-7 gap-1.5 px-2 text-xs",
        )}
      >
        <ExternalLink size={14} />
        {t(($) => {
          return $.artifacts.actions.openNewTab;
        })}
      </a>
    );
  }
  if (previewable) {
    return (
      <Button
        type="button"
        variant="quiet"
        size="sm"
        className="h-7 gap-1.5 px-2 text-xs"
        onClick={onOpenPreview}
      >
        <Eye size={14} />
        {t(($) => {
          return $.artifacts.preview.badge;
        })}
      </Button>
    );
  }
  return (
    <Button
      type="button"
      variant="quiet"
      size="sm"
      className="h-7 gap-1.5 px-2 text-xs"
      onClick={onDirectDownload}
    >
      <Download size={14} />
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
      tooltipSide="top"
      type="button"
      variant="quiet"
      size="icon-sm"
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

function ArtifactLinkHoverCardBody({
  card,
  hoverCardKey,
}: {
  readonly card: ArtifactMarkdownCard;
  readonly hoverCardKey: string;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const openArtifact = useSet(openMarkdownArtifact$);
  const closeHoverCard = useSet(closeArtifactHoverCard$);
  const setSubmenuOpen = useSet(setArtifactHoverCardSubmenuOpen$);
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
  const title = item?.file.title ?? filename;
  const contentType = item?.file.contentType ?? display.contentType;
  const artifactKind = item?.file.artifactKind;
  const subtitle = item
    ? artifactTitleSubtitle(display.kind, item.file, {
        bytes: byteFormats,
        generatedTime: generatedTimeFormat,
      })
    : artifactFallbackSubtitle(display.kind, filename);
  const syncTarget = item
    ? artifactSidebarSyncTarget({ threadId, file: item.file })
    : undefined;
  const previewable = display.kind !== "file" || isOfficeFilePreview(filename);
  const copyTarget = resolveCopyTarget(signals.url, shareUrl, urlChanges);

  const handleOpenPreview = () => {
    closeHoverCard(hoverCardKey);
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
      <div className="flex items-center justify-between gap-1 rounded-b-xl border-t border-border/60 bg-muted/20 px-2 py-1.5">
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
          onDirectDownload={handleDirectDownload}
        />
        <div className="flex shrink-0 items-center gap-0.5">
          {copyTarget !== null && (
            <ArtifactHoverCardCopyButton copyTarget={copyTarget} />
          )}
          <ArtifactShareButton
            surface="hover-card"
            shareUrl={shareUrl}
            url={signals.url}
            ariaLabel={t(($) => {
              return $.artifacts.actions.shareArtifact;
            })}
            onOpenChange={(open) => {
              setSubmenuOpen("share", open);
            }}
          />
          <ArtifactDownloadMenu
            surface="hover_card"
            ariaLabel={t(($) => {
              return $.artifacts.actions.downloadArtifact;
            })}
            artifactKind={artifactKind}
            contentType={contentType}
            previewKind={display.kind}
            filename={filename}
            syncTarget={syncTarget}
            url={signals.url}
            onOpenChange={(open) => {
              setSubmenuOpen("download", open);
            }}
          />
        </div>
      </div>
    </div>
  );
}

export function ArtifactLinkHoverCard({
  card,
  hoverCardKey,
  trigger,
}: {
  readonly card: ArtifactMarkdownCard;
  readonly hoverCardKey: string;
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
          <ArtifactLinkHoverCardBody card={card} hoverCardKey={hoverCardKey} />
        )}
      </HoverCardContent>
    </HoverCard>
  );
}
