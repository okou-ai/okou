import { artifactTitles$ } from "../../signals/artifacts-page/owned-artifacts.ts";
import { artifactDisplayTitle } from "./artifact-display.ts";
import { ApprovalCard } from "./approval-card.tsx";
import { useDesktopFileMenu } from "./desktop-menu.ts";
import { isTextPreviewKind } from "../../signals/text-preview.ts";
import { useTranslation } from "react-i18next";

import { attachmentThumbnailUrl } from "../../signals/attachment-resource-url.ts";
import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import { contentTypeForBodyPreviewKind } from "../../signals/chat-page/parse-body-blocks.ts";
import type { PlanUpgradeSignals } from "../../signals/chat-page/plan-upgrade-block.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { Reason, detach } from "../../signals/utils.ts";
import type { ImageLoadSignals } from "../../signals/image-load.ts";
import { ArtifactThumbnailImage } from "./artifact-thumbnail.tsx";
import { AttachmentPreview } from "./attachment-preview.tsx";
import { publicAttachmentUrl } from "./attachment-url";
import { Button, cn } from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { AlertCircle, Coins, Image, Loader2, Play } from "lucide-react";
import type {
  MouseEvent as ReactMouseEvent,
  ReactElement,
  ReactNode,
} from "react";
import type { MarkdownCardRef } from "../../signals/chat-page/markdown-card-ref.ts";
import { openMessageAttachment$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import { BrowserSessionCard } from "./browser-session-card.tsx";
import { BrowserUserActionCard } from "./browser-user-action-card.tsx";
import { ElicitationActionCard } from "./elicitation-action-card.tsx";
import { OptionsActionCard } from "./options-action-card.tsx";
import {
  ChatActionCard,
  ChatActionCardBody,
} from "./components/chat-action-card.tsx";
import { billingStatusAsync$ } from "../../signals/okou-page/billing.ts";

type ChatImagePreviewLinkProps = {
  threadId: string;
  attachment: boolean;
  preview: (mode?: "sidebar") => unknown;
  alt: string;
  filename: string;
  ariaLabel: string;
  load: ImageLoadSignals;
  onPreview: () => void;
  resourceUrl$: ArtifactSignals["resourceUrl$"];
  thumbnailSource$: ArtifactSignals["thumbnailSource$"];
  url: string;
};

// 3x target for the w-[50px] aspect-[10/9] inline attachment thumbnail.
const CHAT_INLINE_IMAGE_THUMBNAIL_SIZE = { width: 160, height: 144 } as const;

const CHAT_INLINE_MEDIA_PREVIEW_CHROME_CLASS = cn(
  "border border-foreground/10 transition-[scale,border-color] duration-200",
  "hover:scale-[1.015] hover:border-foreground/20",
);

const CHAT_INLINE_MEDIA_THUMBNAIL_PREVIEW_CLASS = cn(
  "aspect-[10/9] w-[50px] max-w-full rounded-lg",
  CHAT_INLINE_MEDIA_PREVIEW_CHROME_CLASS,
);
const CHAT_INLINE_IMAGE_PREVIEW_CLASS = cn(
  CHAT_INLINE_MEDIA_THUMBNAIL_PREVIEW_CLASS,
  "bg-muted/30",
);
const CHAT_INLINE_VIDEO_BODY_PREVIEW_CLASS = cn(
  "aspect-[16/10] w-[min(100%,400px)] max-w-full rounded-lg",
  CHAT_INLINE_MEDIA_PREVIEW_CHROME_CLASS,
);

function ChatImagePreviewLink({
  threadId,
  attachment,
  preview,
  alt,
  filename,
  ariaLabel,
  load,
  onPreview,
  resourceUrl$,
  thumbnailSource$,
  url,
}: ChatImagePreviewLinkProps) {
  const menu = useDesktopFileMenu();
  const imageStatus = useGet(load.status$);
  const markLoaded = useSet(load.loaded$);
  const markFailed = useSet(load.failed$);
  const imageUrl = publicAttachmentUrl(url);
  const resourceUrl = useLastResolved(resourceUrl$) ?? null;
  const thumbnailSource = useLastResolved(thumbnailSource$) ?? null;
  const previewImageUrl = thumbnailSource
    ? attachmentThumbnailUrl(thumbnailSource, CHAT_INLINE_IMAGE_THUMBNAIL_SIZE)
    : null;

  const showPlaceholder = imageStatus !== "loaded";

  const openPreview = (event: ReactMouseEvent<HTMLAnchorElement>) => {
    if (
      event.metaKey ||
      event.ctrlKey ||
      event.shiftKey ||
      event.altKey ||
      event.button !== 0
    ) {
      return;
    }
    event.preventDefault();
    onPreview();
  };

  return (
    <a
      data-markdown-ui
      href={resourceUrl ?? imageUrl}
      onContextMenu={(event) => {
        if (!showPlaceholder) {
          menu(event, {
            url,
            filename,
            image: true,
            preview,
            threadId,
            shareAvailable: !attachment,
          });
        }
      }}
      onClick={openPreview}
      className={cn(
        "group/image-preview inline-grid self-start grid-cols-[minmax(0,1fr)] grid-rows-[minmax(0,1fr)] align-top overflow-hidden",
        CHAT_INLINE_IMAGE_PREVIEW_CLASS,
      )}
      aria-label={ariaLabel}
    >
      {showPlaceholder && (
        <span
          data-testid="chat-image-preview-loading"
          className="col-start-1 row-start-1 z-10 flex h-full w-full min-h-0 min-w-0 items-center justify-center bg-muted/70 text-muted-foreground"
        >
          {imageStatus === "loading" ? (
            <Loader2 size={18} className="animate-spin" />
          ) : (
            <Image size={18} />
          )}
        </span>
      )}
      {previewImageUrl !== null ? (
        <img
          key={previewImageUrl}
          src={previewImageUrl}
          alt={alt}
          loading="lazy"
          onLoad={markLoaded}
          onError={markFailed}
          className={cn(
            "col-start-1 row-start-1 block h-full w-full min-h-0 min-w-0 object-contain",
            showPlaceholder && "opacity-0",
          )}
        />
      ) : null}
    </a>
  );
}

function videoPosterFrameUrl(url: string): string {
  const hashIndex = url.indexOf("#");
  const urlWithoutHash = hashIndex === -1 ? url : url.slice(0, hashIndex);
  return `${urlWithoutHash}#t=0.001`;
}

export function ChatVideoPreviewButton({
  signals,
  ariaLabel,
  filename,
  compact,
  onPreview,
  testId,
  unavailableLabel,
}: {
  signals: ArtifactSignals;
  ariaLabel: string;
  filename: string;
  compact: boolean;
  onPreview: () => void;
  testId?: string;
  unavailableLabel?: string;
}) {
  const previewImageLoadable = useLastLoadable(signals.previewImageUrl$);
  const previewImagePending = previewImageLoadable.state === "loading";
  const previewImageUrl =
    previewImageLoadable.state === "hasData"
      ? previewImageLoadable.data
      : undefined;
  const videoUrl = useLastResolved(signals.resourceUrl$) ?? null;
  const posterVideoUrl =
    videoUrl === null ? undefined : videoPosterFrameUrl(videoUrl);
  const videoFallback = (
    <video
      src={posterVideoUrl}
      preload="metadata"
      muted
      playsInline
      aria-hidden="true"
      className="absolute inset-0 h-full w-full object-contain"
      data-testid="chat-video-preview-fallback"
    />
  );

  return (
    <button
      data-markdown-ui
      type="button"
      data-testid={testId}
      onClick={onPreview}
      aria-label={ariaLabel}
      aria-description={filename}
      className={cn(
        "group/video-preview relative inline-flex items-center justify-center overflow-hidden",
        compact
          ? CHAT_INLINE_MEDIA_THUMBNAIL_PREVIEW_CLASS
          : CHAT_INLINE_VIDEO_BODY_PREVIEW_CLASS,
      )}
    >
      <span
        data-testid="chat-video-preview-poster"
        className="block bg-overlay h-full w-full"
      />
      {unavailableLabel ? (
        <span
          role="status"
          className="absolute inset-0 flex items-center justify-center p-3 text-sm text-on-filled"
        >
          {unavailableLabel}
        </span>
      ) : previewImageUrl ? (
        <ArtifactThumbnailImage
          src={previewImageUrl}
          load={signals.previewImageLoad}
          testId="chat-video-preview-thumbnail"
          className="absolute inset-0 h-full w-full object-contain"
          fallback={videoFallback}
        />
      ) : previewImagePending ? null : (
        videoFallback
      )}
      {!unavailableLabel && (
        <span className="absolute inset-0 flex items-center justify-center bg-overlay/10 transition-colors group-hover/video-preview:bg-overlay/35">
          <span className="flex h-9 w-9 items-center justify-center rounded-full bg-overlay/55 text-on-filled shadow-lg transition-transform group-hover/video-preview:scale-105">
            <Play size={17} />
          </span>
        </span>
      )}
    </button>
  );
}

/**
 * Renders action slots and explicit artifact preview cards. Artifact links and
 * image tiles keep their own Markdown renderers while sharing these signals.
 */
export function MarkdownCardView({
  card,
  occurrence = card,
  label,
}: {
  card: MarkdownCardRef;
  occurrence?: object;
  label?: string;
  children?: ReactNode;
}) {
  if (card.kind === "artifact") {
    return (
      <ArtifactCardView
        signals={card.signals}
        threadId={card.threadId}
        eventId={card.eventId}
        label={label}
      />
    );
  }
  return renderMarkdownActionCard(card, occurrence);
}

function renderMarkdownActionCard(
  card: Exclude<MarkdownCardRef, { kind: "artifact" }>,
  occurrence: object,
): ReactElement {
  switch (card.kind) {
    case "chat-action": {
      return <ApprovalCard signals={card.signals} occurrence={occurrence} />;
    }
    case "unavailable-action": {
      return <UnavailableActionCard />;
    }
    case "plan-upgrade": {
      return <PlanUpgradeCard signals={card.signals} />;
    }
    case "browser-session": {
      return <BrowserSessionCard signals={card.signals} />;
    }
    case "browser-user-action": {
      return <BrowserUserActionCard signals={card.signals} />;
    }
    case "elicitation-action": {
      return <ElicitationActionCard signals={card.signals} />;
    }
    case "options-action": {
      return <OptionsActionCard signals={card.signals} />;
    }
  }
}

/** The image/video card owns loading and presentation. Its caller owns the click. */
export function MessageMediaPreview({
  threadId,
  preview,
  kind,
  signals,
  filename,
  title,
  attachment = false,
  onPreview,
}: {
  kind: "image" | "video";
  signals: ArtifactSignals;
  filename: string;
  threadId: string;
  preview?: (mode?: "sidebar") => unknown;
  title?: string;
  attachment?: boolean;
  onPreview: () => void;
}) {
  const { t } = useTranslation();
  const titles = useGet(artifactTitles$);
  const access = useLastResolved(signals.presignedToken$);
  const name = artifactDisplayTitle(
    titles,
    { filename, kind, url: signals.url },
    { artifactId: access?.artifactId, title: access?.title ?? title },
  );
  const ariaLabel = t(
    ($) => {
      return $.chat.attachments.previewFile;
    },
    { filename: name },
  );
  if (kind === "image") {
    return (
      <ChatImagePreviewLink
        preview={preview ?? onPreview}
        threadId={threadId}
        attachment={attachment}
        alt={name}
        filename={filename}
        ariaLabel={ariaLabel}
        onPreview={onPreview}
        load={signals.previewImageLoad}
        resourceUrl$={signals.linkUrl$}
        thumbnailSource$={signals.thumbnailSource$}
        url={signals.url}
      />
    );
  }
  return (
    <ChatVideoPreviewButton
      signals={signals}
      ariaLabel={ariaLabel}
      compact={attachment}
      filename={name}
      onPreview={onPreview}
    />
  );
}

function ArtifactCardView({
  eventId,
  signals,
  threadId,
  label,
}: {
  signals: ArtifactSignals;
  eventId: string;
  threadId: string;
  label?: string;
}) {
  const viewSignal = useViewSignal();
  const openArtifact = useSet(openMessageAttachment$);
  const preview = (imagePreviewMode?: "sidebar") => {
    return openArtifact(
      { kind: "artifact", eventId, threadId, signals, imagePreviewMode },
      viewSignal,
    );
  };
  const openPreview = () => {
    detach(preview(), Reason.DomCallback);
  };
  const menu = useDesktopFileMenu();
  const display = useLastResolved(signals.descriptor$) ?? signals;
  const title = artifactDisplayTitle(useGet(artifactTitles$), display, {
    ...display,
    title: display.title ?? (display.kind === "html" ? label : undefined),
  });
  const previewSupported =
    useLastResolved(signals.previewSupported$) ?? signals.previewSupported;
  if (display.kind === "image" || display.kind === "video") {
    return (
      <MessageMediaPreview
        preview={preview}
        threadId={threadId}
        kind={display.kind}
        signals={signals}
        filename={display.filename}
        title={title}
        onPreview={openPreview}
      />
    );
  }
  return (
    <span
      className="contents"
      onContextMenu={(event) => {
        menu(event, {
          url: signals.url,
          filename: display.filename,
          threadId,
          preview: previewSupported ? preview : undefined,
          shareAvailable: previewSupported,
        });
      }}
    >
      <AttachmentPreview
        preview={signals}
        threadId={threadId}
        title={title}
        attachment={{
          filename: display.filename,
          url: signals.url,
          contentType:
            display.contentType ?? contentTypeForBodyPreviewKind(display.kind),
        }}
        onPreviewFile={openPreview}
        previewSupported={previewSupported}
        text$={isTextPreviewKind(display.kind) ? signals.text$ : undefined}
      />
    </span>
  );
}

function UnavailableActionCard() {
  const { t } = useTranslation();
  return (
    <ChatActionCard data-testid="unavailable-action-card">
      <ChatActionCardBody
        icon={<AlertCircle size={22} className="text-muted-foreground" />}
        title={t(($) => {
          return $.chat.actionUnavailable.title;
        })}
        description={t(($) => {
          return $.chat.actionUnavailable.description;
        })}
      />
    </ChatActionCard>
  );
}

export function PlanUpgradeCard({ signals }: { signals: PlanUpgradeSignals }) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const open = useSet(signals.open$);
  const billing = useLastLoadable(billingStatusAsync$);

  const handleClick = () => {
    detach(open("chat_upgrade_card", viewSignal), Reason.DomCallback);
  };

  const pending = billing.state === "loading";
  const available =
    billing.state === "hasData" && billing.data.tier !== "limited-free-1";

  return (
    <ChatActionCard
      data-testid={
        pending
          ? "plan-upgrade-card-loading"
          : available
            ? "plan-upgrade-card"
            : "unavailable-action-card"
      }
      aria-busy={pending}
    >
      <ChatActionCardBody
        icon={
          pending ? (
            <Loader2 size={22} className="animate-spin" />
          ) : (
            <Coins size={22} />
          )
        }
        title={t(($) => {
          return available || pending
            ? $.chat.billing.upgradeWorkspace
            : $.chat.actionUnavailable.title;
        })}
        description={t(($) => {
          return available || pending
            ? $.chat.billing.comparePlansDescription
            : $.chat.actionUnavailable.description;
        })}
      >
        <Button
          type="button"
          onClick={handleClick}
          disabled={!available}
          className="min-w-0 px-3"
        >
          <span className="truncate">
            {t(($) => {
              return $.chat.billing.comparePlans;
            })}
          </span>
        </Button>
      </ChatActionCardBody>
    </ChatActionCard>
  );
}
