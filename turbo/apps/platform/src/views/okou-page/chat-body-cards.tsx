import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { Computed } from "ccstate";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { isTextPreviewKind } from "../../signals/text-preview.ts";
import { useCardReceipt } from "./use-card-receipt.ts";
import type { ChatActionCallback } from "../../signals/chat-page/action-callback.ts";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import { now } from "../../lib/time.ts";
import { attachmentThumbnailUrl } from "../../signals/attachment-resource-url.ts";
import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import type {
  CatalogConnectorSignals,
  ConnectorSignals,
  CustomConnectorSignals,
  CustomReconnectConnectorSignals,
  ReconnectConnectorStatus,
  ExactReconnectConnectorSignals,
} from "../../signals/chat-page/connector-action-block.ts";
import { contentTypeForBodyPreviewKind } from "../../signals/chat-page/parse-body-blocks.ts";
import type { PermissionSignals } from "../../signals/chat-page/permission-card-signals.ts";
import { PermissionBatchContent } from "../permission-allow/permission-batch-content.tsx";
import type { PlanUpgradeSignals } from "../../signals/chat-page/plan-upgrade-block.ts";
import type {
  PlatformConnectorPermissionMetadata,
  PlatformUserPermissionGrant,
} from "../../signals/connector-domain.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  applyPermissionAndResumeChat$,
  findPermissionInMetadata,
  resolveUserPermissionGrantPolicy,
} from "../../signals/permission-allow/permission-allow-signals.ts";
import {
  DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN,
  permissionGrantExpiresInByScope$,
  setPermissionGrantExpiresIn$,
} from "../../signals/permission-allow/permission-grant-expiration.ts";
import { isActiveUserPermissionGrant } from "../../signals/user-permission-grants.ts";
import { Reason, detach } from "../../signals/utils.ts";
import type { ImageLoadSignals } from "../../signals/image-load.ts";
import { builtinConnectorCurrentConnectionStatus } from "../../signals/okou-page/settings/connectors.ts";
import { PermissionGrantDurationSelect } from "../components/permission-grant-duration-select.tsx";
import { ConnectorCard } from "./components/settings/connector-card.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { ArtifactThumbnailImage } from "./artifact-thumbnail.tsx";
import { AttachmentPreview } from "./attachment-preview.tsx";
import { publicAttachmentUrl } from "./attachment-url";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-contracts";
import { Button, Skeleton, cn } from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { AlertCircle, Coins, Image, Loader2, Play } from "lucide-react";
import type {
  MouseEvent as ReactMouseEvent,
  ReactElement,
  ReactNode,
} from "react";

import type { MarkdownCardRef } from "../../signals/chat-page/markdown-card-ref.ts";
import { openMarkdownArtifact$ } from "../../signals/okou-page/markdown-artifact-preview.ts";
import { BrowserSessionCard } from "./browser-session-card.tsx";
import { BrowserUserActionCard } from "./browser-user-action-card.tsx";
import { ElicitationActionCard } from "./elicitation-action-card.tsx";
import { BrowserAuthorizationCard } from "./browser-authorization-card.tsx";
import { ComputerUseAuthorizationCard } from "./computer-use-authorization-card.tsx";
import { ChatCard } from "./components/chat-card.tsx";
import {
  CHAT_NOTICE_CARD_HEIGHT_CLASS,
  ChatNoticeCard,
} from "./components/chat-notice-card.tsx";
import { HostAuthorizationCard } from "./host-authorization-card.tsx";
import { BankingActionCard } from "./banking-action-card.tsx";
import { WalletActionCard } from "./wallet-action-card.tsx";
import { ConnectorAccountActionCard } from "./connector-account-action-card.tsx";
import { RemoteDeviceApprovalCard } from "./remote-device-approval-card.tsx";
import { SubscriptionResetCard } from "./subscription-reset-card.tsx";
import { MailDraftCard } from "./mail-draft-card.tsx";
import { MailDraftBatchCard } from "./mail-draft-batch-card.tsx";
import { billingStatusAsync$ } from "../../signals/okou-page/billing.ts";

type ChatImagePreviewLinkProps = {
  alt: string;
  ariaLabel: string;
  imageClassName: string;
  linkClassName: string;
  load: ImageLoadSignals;
  onPreview: () => void;
  placeholderClassName: string;
  resourceUrl$: ArtifactSignals["resourceUrl$"];
  thumbnailSource$: ArtifactSignals["thumbnailSource$"];
  url: string;
};

// 3x target for the w-[50px] aspect-[10/9] inline attachment thumbnail.
const CHAT_INLINE_IMAGE_THUMBNAIL_SIZE = { width: 160, height: 144 } as const;

const CHAT_INLINE_MEDIA_PREVIEW_CHROME_CLASS = cn(
  "border border-foreground/10 transition-all duration-200",
  "hover:scale-[1.015] hover:border-foreground/20",
);

const CHAT_INLINE_MEDIA_THUMBNAIL_PREVIEW_CLASS = cn(
  "aspect-[10/9] w-[50px] max-w-full rounded-lg",
  CHAT_INLINE_MEDIA_PREVIEW_CHROME_CLASS,
);
export const CHAT_INLINE_IMAGE_PREVIEW_CLASS = cn(
  CHAT_INLINE_MEDIA_THUMBNAIL_PREVIEW_CLASS,
  "bg-muted/30",
);
export const CHAT_INLINE_VIDEO_ATTACHMENT_PREVIEW_CLASS = cn(
  CHAT_INLINE_MEDIA_THUMBNAIL_PREVIEW_CLASS,
  "bg-black",
);
export const CHAT_INLINE_VIDEO_BODY_PREVIEW_CLASS = cn(
  "aspect-[16/10] w-[min(100%,400px)] max-w-full rounded-lg",
  CHAT_INLINE_MEDIA_PREVIEW_CHROME_CLASS,
  "bg-black",
);

export function ChatImagePreviewLink({
  alt,
  ariaLabel,
  imageClassName,
  linkClassName,
  load,
  onPreview,
  placeholderClassName,
  resourceUrl$,
  thumbnailSource$,
  url,
}: ChatImagePreviewLinkProps) {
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
      onClick={openPreview}
      className={cn(
        "group/image-preview inline-grid self-start grid-cols-[minmax(0,1fr)] grid-rows-[minmax(0,1fr)] align-top overflow-hidden",
        linkClassName,
      )}
      aria-label={ariaLabel}
    >
      {showPlaceholder && (
        <span
          data-testid="chat-image-preview-loading"
          className={cn(
            "col-start-1 row-start-1 z-10 flex min-h-0 min-w-0 items-center justify-center bg-muted/70 text-muted-foreground",
            placeholderClassName,
          )}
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
            "col-start-1 row-start-1 min-h-0 min-w-0",
            imageClassName,
            showPlaceholder && "opacity-0",
          )}
        />
      ) : null}
    </a>
  );
}

type ChatVideoPreviewButtonProps = {
  resourceUrl$: ArtifactSignals["resourceUrl$"];
  ariaLabel: string;
  buttonClassName: string;
  filename: string;
  onPreview: () => void;
  posterClassName: string;
  posterLoad: ImageLoadSignals;
  previewImageUrl$: ArtifactSignals["previewImageUrl$"];
  videoClassName: string;
  testId?: string;
  unavailableLabel?: string;
};

function videoPosterFrameUrl(url: string): string {
  const hashIndex = url.indexOf("#");
  const urlWithoutHash = hashIndex === -1 ? url : url.slice(0, hashIndex);
  return `${urlWithoutHash}#t=0.001`;
}

export function ChatVideoPreviewButton({
  resourceUrl$,
  ariaLabel,
  buttonClassName,
  filename,
  onPreview,
  posterClassName,
  posterLoad,
  previewImageUrl$,
  videoClassName,
  testId,
  unavailableLabel,
}: ChatVideoPreviewButtonProps) {
  const previewImageLoadable = useLastLoadable(previewImageUrl$);
  const previewImagePending = previewImageLoadable.state === "loading";
  const previewImageUrl =
    previewImageLoadable.state === "hasData"
      ? previewImageLoadable.data
      : undefined;
  const videoUrl = useLastResolved(resourceUrl$) ?? null;
  const posterVideoUrl =
    videoUrl === null ? undefined : videoPosterFrameUrl(videoUrl);
  const videoFallback = (
    <video
      src={posterVideoUrl}
      preload="metadata"
      muted
      playsInline
      aria-hidden="true"
      className={cn("absolute inset-0", videoClassName)}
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
        buttonClassName,
      )}
    >
      <span
        data-testid="chat-video-preview-poster"
        className={cn("block bg-black", posterClassName)}
      />
      {unavailableLabel ? (
        <span
          role="status"
          className="absolute inset-0 flex items-center justify-center p-3 text-sm text-white"
        >
          {unavailableLabel}
        </span>
      ) : previewImageUrl ? (
        <ArtifactThumbnailImage
          src={previewImageUrl}
          load={posterLoad}
          testId="chat-video-preview-thumbnail"
          className={cn("absolute inset-0", videoClassName)}
          fallback={videoFallback}
        />
      ) : previewImagePending ? null : (
        videoFallback
      )}
      {!unavailableLabel && (
        <span className="absolute inset-0 flex items-center justify-center bg-black/10 transition-colors group-hover/video-preview:bg-black/35">
          <span className="flex h-9 w-9 items-center justify-center rounded-full bg-black/55 text-white shadow-lg transition-transform group-hover/video-preview:scale-105">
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
  label,
  children,
}: {
  card: MarkdownCardRef;
  label?: string;
  children?: ReactNode;
}) {
  if (card.kind === "mail-draft-batch") {
    return (
      <MailDraftBatchCard key={card.signals.batchId} signals={card.signals}>
        {children}
      </MailDraftBatchCard>
    );
  }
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
  if (
    card.kind === "connector-action" ||
    card.kind === "permission-action" ||
    card.kind === "permission-batch-action"
  ) {
    return (
      <FollowupCard callback={card.signals}>
        {renderMarkdownActionCard(card)}
      </FollowupCard>
    );
  }
  return renderMarkdownActionCard(card);
}

function FollowupCard({
  callback,
  children,
}: {
  callback: ChatActionCallback;
  children: ReactElement;
}) {
  const receipt = useCardReceipt(callback);
  if (!receipt) {
    return children;
  }
  return (
    <ChatCard
      role="status"
      className={cn(
        "flex w-full items-center px-4 text-sm text-muted-foreground",
        CHAT_ACTION_CARD_HEIGHT_CLASS,
      )}
    >
      {receipt}
    </ChatCard>
  );
}

type AuthorizationActionCardRef = Extract<
  MarkdownCardRef,
  {
    kind:
      | "computer-use-authorization"
      | "browser-authorization"
      | "vnc-authorization"
      | "ssh-authorization";
  }
>;

function renderAuthorizationActionCard(
  card: AuthorizationActionCardRef,
): ReactElement {
  switch (card.kind) {
    case "computer-use-authorization": {
      return <ComputerUseAuthorizationCard signals={card.signals} />;
    }
    case "browser-authorization": {
      return <BrowserAuthorizationCard signals={card.signals} />;
    }
    case "vnc-authorization":
    case "ssh-authorization": {
      return <HostAuthorizationCard signals={card.signals} />;
    }
  }
}

function renderMarkdownActionCard(
  card: Exclude<MarkdownCardRef, { kind: "artifact" | "mail-draft-batch" }>,
): ReactElement {
  switch (card.kind) {
    case "subscription-reset": {
      return <SubscriptionResetCard signals={card.signals} />;
    }
    case "connector-action": {
      return <ConnectorActionCard signals={card.signals} />;
    }
    case "connector-account-action": {
      return <ConnectorAccountActionCard signals={card.signals} />;
    }
    case "remote-device-approval": {
      return <RemoteDeviceApprovalCard signals={card.signals} />;
    }
    case "permission-action": {
      return <PermissionActionCard signals={card.signals} />;
    }
    case "permission-batch-action": {
      return (
        <ChatCard
          data-testid="permission-batch-action-card"
          className={cn("w-full", CHAT_ACTION_CARD_HEIGHT_CLASS)}
        >
          <PermissionBatchContent
            signals={card.signals}
            detailsHref={card.originalUrl}
          />
        </ChatCard>
      );
    }
    case "banking-action": {
      return <BankingActionCard signals={card.signals} />;
    }
    case "wallet-action": {
      return <WalletActionCard signals={card.signals} />;
    }
    case "unavailable-action": {
      return <UnavailableActionCard />;
    }
    case "plan-upgrade": {
      return <PlanUpgradeCard signals={card.signals} />;
    }
    case "mail-draft": {
      return <MailDraftCard signals={card.signals} />;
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
    default: {
      return renderAuthorizationActionCard(card);
    }
  }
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
  const pageSignal = useGet(pageSignal$);
  const { t } = useTranslation();
  const openArtifact = useSet(openMarkdownArtifact$);
  const openPreview = () => {
    detach(
      openArtifact(
        { kind: "artifact", eventId, threadId, signals },
        pageSignal,
      ),
      Reason.DomCallback,
    );
  };
  const display = useLastResolved(signals.descriptor$) ?? signals;
  const directDownloadEnabled =
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.ChatDirectDownloadUnsupportedFiles
    ] === true;
  const resolvedPreviewSupported =
    useLastResolved(signals.previewSupported$) ?? signals.previewSupported;
  const previewSupported = !directDownloadEnabled || resolvedPreviewSupported;
  const previewImageLoadable = useLastLoadable(signals.previewImageUrl$);
  const previewImagePending = previewImageLoadable.state === "loading";
  const previewImageUrl =
    previewImageLoadable.state === "hasData"
      ? previewImageLoadable.data
      : undefined;

  if (display.kind === "image") {
    return (
      <ChatImagePreviewLink
        alt={display.filename}
        ariaLabel={t(
          ($) => {
            return $.chat.attachments.previewFile;
          },
          {
            filename: display.filename,
          },
        )}
        imageClassName="block h-full w-full object-contain"
        linkClassName={CHAT_INLINE_IMAGE_PREVIEW_CLASS}
        onPreview={openPreview}
        load={signals.previewImageLoad}
        placeholderClassName="h-full w-full"
        resourceUrl$={signals.linkUrl$}
        thumbnailSource$={signals.thumbnailSource$}
        url={signals.url}
      />
    );
  }
  if (display.kind === "video") {
    return (
      <ChatVideoPreviewButton
        resourceUrl$={signals.resourceUrl$}
        ariaLabel={t(
          ($) => {
            return $.chat.attachments.previewFile;
          },
          {
            filename: display.filename,
          },
        )}
        buttonClassName={CHAT_INLINE_VIDEO_BODY_PREVIEW_CLASS}
        filename={display.filename}
        onPreview={openPreview}
        posterClassName="h-full w-full"
        posterLoad={signals.previewImageLoad}
        previewImageUrl$={signals.previewImageUrl$}
        videoClassName="h-full w-full object-contain"
      />
    );
  }
  return (
    <AttachmentPreview
      preview={signals}
      threadId={threadId}
      attachment={{
        filename: display.kind === "html" && label ? label : display.filename,
        url: signals.url,
        contentType:
          display.contentType ?? contentTypeForBodyPreviewKind(display.kind),
        ...(previewImagePending ? { previewImagePending: true } : {}),
        ...(previewImageUrl ? { previewImageUrl } : {}),
      }}
      onPreviewFile={openPreview}
      previewSupported={previewSupported}
      previewImageLoad={signals.previewImageLoad}
      text$={isTextPreviewKind(display.kind) ? signals.text$ : undefined}
    />
  );
}

const CHAT_ACTION_CARD_HEIGHT_CLASS = CHAT_NOTICE_CARD_HEIGHT_CLASS;

function UnavailableActionCard({ fillFrame = false }: { fillFrame?: boolean }) {
  const { t } = useTranslation();
  return (
    <ChatCard
      data-testid="unavailable-action-card"
      className={cn(
        "flex w-full items-center gap-3 p-3 text-left",
        fillFrame ? "h-full" : "h-[88px]",
      )}
    >
      <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40 text-muted-foreground">
        <AlertCircle size={22} />
      </div>
      <div className="min-w-0">
        <div className="truncate text-[0.9375rem] font-medium text-foreground">
          {t(($) => {
            return $.chat.actionUnavailable.title;
          })}
        </div>
        <div className="mt-0.5 line-clamp-2 text-sm leading-5 text-muted-foreground">
          {t(($) => {
            return $.chat.actionUnavailable.description;
          })}
        </div>
      </div>
    </ChatCard>
  );
}

function ConnectorActionCardSkeleton() {
  return (
    <Skeleton
      data-testid="connector-action-card-loading"
      className={cn("h-full w-full rounded-[var(--okou-chat-card-radius)]")}
    />
  );
}

function CatalogConnectorActionCard({
  signals,
}: {
  signals: CatalogConnectorSignals;
}) {
  const pageSignal = useGet(pageSignal$);
  const catalogItemLoadable = useLastLoadable(signals.catalogItem$);
  const catalogItem = useLastResolved(signals.catalogItem$);
  const connected = useLastResolved(signals.connected$) ?? false;
  const completeLoadable = useLoadable(signals.complete$);
  const complete =
    completeLoadable.state === "hasData" && completeLoadable.data;
  const [activateLoadable, activate] = useLoadableSet(signals.activate$);
  const loading =
    completeLoadable.state === "loading" ||
    activateLoadable.state === "loading";
  if (!catalogItem && catalogItemLoadable.state === "loading") {
    return <ConnectorActionCardSkeleton />;
  }
  if (!catalogItem) {
    return <UnavailableActionCard fillFrame />;
  }

  return (
    <ConnectorCard
      variant="action"
      className={cn(
        "h-full justify-between rounded-[var(--okou-chat-card-radius)] border-border/70 px-4",
      )}
      icon={<ConnectorIcon icon={catalogItem.icon} size={22} />}
      label={catalogItem.label}
      description={catalogItem.description}
      connected={connected}
      complete={complete}
      reconnectRequired={
        builtinConnectorCurrentConnectionStatus(catalogItem) ===
        "reconnect-required"
      }
      busy={loading}
      onActivate={() => {
        detach(activate(pageSignal), Reason.DomCallback);
      }}
    />
  );
}

function ExactReconnectConnectorActionCard({
  signals,
}: {
  signals: ExactReconnectConnectorSignals | CustomReconnectConnectorSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const status$: Computed<Promise<ReconnectConnectorStatus>> = signals.status$;
  const statusLoadable = useLoadable(status$);
  const status = useLastResolved(status$);
  const [activateLoadable, activate] = useLoadableSet(signals.activate$);
  const accountLabelOf = useConnectorAccountLabel();

  if (statusLoadable.state === "hasError") {
    return (
      <ChatCard className="flex h-full w-full items-center gap-3 px-4 py-3">
        <span className="min-w-0 flex-1 line-clamp-3 text-sm leading-5 text-muted-foreground">
          {t(($) => {
            return $.chat.connectorAccountApproval.loadFailed;
          })}
        </span>
      </ChatCard>
    );
  }
  if (!status) {
    return <ConnectorActionCardSkeleton />;
  }
  if (status.kind === "unavailable") {
    return <UnavailableActionCard fillFrame />;
  }

  const connector = status.connector;
  const connectorLabel =
    "displayName" in connector ? connector.displayName : connector.label;
  const accountLabel = accountLabelOf(status.account);
  const connectionState =
    status.account.connectionStatus === "connected"
      ? t(($) => {
          return $.connectors.card.connected;
        })
      : t(($) => {
          return $.connectors.accounts.reconnectRequired;
        });
  return (
    <ConnectorCard
      variant="action"
      className={cn(
        "h-full justify-between rounded-[var(--okou-chat-card-radius)] border-border/70 px-4",
      )}
      icon={
        "displayName" in connector ? (
          <CustomConnectorIcon
            id={connector.id}
            iconDataUrl={connector.iconDataUrl}
            displayName={connector.displayName}
            size={22}
          />
        ) : (
          <ConnectorIcon icon={connector.icon} size={22} />
        )
      }
      label={
        accountLabel === connectorLabel
          ? accountLabel
          : `${connectorLabel} · ${accountLabel}`
      }
      description={
        "description" in connector && connector.description
          ? `${connectionState} · ${connector.description}`
          : connectionState
      }
      connected={status.account.connectionStatus === "connected"}
      complete={false}
      reconnectRequired
      busy={activateLoadable.state === "loading"}
      onActivate={() => {
        detach(activate(pageSignal), Reason.DomCallback);
      }}
    />
  );
}

function CustomConnectorActionCard({
  signals,
}: {
  signals: CustomConnectorSignals;
}) {
  const pageSignal = useGet(pageSignal$);
  const connectorLoadable = useLastLoadable(signals.connector$);
  const connector = useLastResolved(signals.connector$);
  const connected = useLastResolved(signals.connected$) ?? false;
  const completeLoadable = useLoadable(signals.complete$);
  const complete =
    completeLoadable.state === "hasData" && completeLoadable.data;
  const [activateLoadable, activate] = useLoadableSet(signals.activate$);
  const loading =
    completeLoadable.state === "loading" ||
    activateLoadable.state === "loading";
  if (!connector && connectorLoadable.state === "loading") {
    return <ConnectorActionCardSkeleton />;
  }
  if (!connector) {
    return <UnavailableActionCard fillFrame />;
  }

  return (
    <ConnectorCard
      variant="action"
      className={cn(
        "h-full justify-between rounded-[var(--okou-chat-card-radius)] border-border/70 px-4",
      )}
      icon={
        <CustomConnectorIcon
          id={connector.id}
          iconDataUrl={connector.iconDataUrl}
          displayName={connector.displayName}
          size={22}
        />
      }
      label={connector.displayName}
      connected={connected}
      complete={complete}
      reconnectRequired={false}
      busy={loading}
      onActivate={() => {
        detach(activate(pageSignal), Reason.DomCallback);
      }}
    />
  );
}

function ConnectorActionCard({ signals }: { signals: ConnectorSignals }) {
  return (
    <div
      data-testid="connector-action-card-shell"
      className={cn("w-full", CHAT_ACTION_CARD_HEIGHT_CLASS)}
    >
      {signals.kind === "catalog" ? (
        <CatalogConnectorActionCard signals={signals} />
      ) : signals.kind === "catalog-reconnect" ||
        signals.kind === "custom-reconnect" ? (
        <ExactReconnectConnectorActionCard signals={signals} />
      ) : (
        <CustomConnectorActionCard signals={signals} />
      )}
    </div>
  );
}

export function PlanUpgradeCard({ signals }: { signals: PlanUpgradeSignals }) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const open = useSet(signals.open$);
  const billing = useLastLoadable(billingStatusAsync$);

  if (signals.presentationRunId) {
    return null;
  }

  const handleClick = () => {
    detach(open("chat_upgrade_card", pageSignal), Reason.DomCallback);
  };

  const pending = billing.state === "loading";
  const available =
    billing.state === "hasData" && billing.data.tier !== "limited-free-1";

  return (
    <ChatNoticeCard
      data-testid={
        pending
          ? "plan-upgrade-card-loading"
          : available
            ? "plan-upgrade-card"
            : "unavailable-action-card"
      }
      aria-busy={pending}
      className="flex min-w-0 flex-col justify-between gap-3 p-3 text-left @[640px]:flex-row @[640px]:items-center @[640px]:justify-between"
    >
      <div className="flex min-w-0 items-center gap-3 @[640px]:flex-1">
        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40">
          {pending ? (
            <Loader2 size={22} className="animate-spin" />
          ) : (
            <Coins size={22} />
          )}
        </div>
        <div className="min-w-0">
          <div className="h-6 truncate text-[0.9375rem] font-medium leading-6 text-foreground">
            {t(($) => {
              return available || pending
                ? $.chat.billing.upgradeWorkspace
                : $.chat.actionUnavailable.title;
            })}
          </div>
          <div className="mt-0.5 h-5 truncate text-sm leading-5 text-muted-foreground">
            {t(($) => {
              return available || pending
                ? $.chat.billing.comparePlansDescription
                : $.chat.actionUnavailable.description;
            })}
          </div>
        </div>
      </div>
      <Button
        type="button"
        onClick={handleClick}
        disabled={!available}
        className="h-9 w-full shrink-0 truncate @[640px]:w-auto @[640px]:max-w-[50%]"
      >
        {t(($) => {
          return $.chat.billing.comparePlans;
        })}
      </Button>
    </ChatNoticeCard>
  );
}

type PermissionAction = "allow" | "deny";

type PermissionActionUserGrant = PlatformUserPermissionGrant;

type PermissionActionCardStatus =
  | { kind: "loading" }
  | { kind: "load-error" }
  | { kind: "save-error" }
  | { kind: "ready" }
  | { kind: "saving" }
  | { kind: "saved" }
  | { kind: "already-applied" }
  | { kind: "missing-target" }
  | { kind: "missing-permission" };

interface LoadableLike<T> {
  state: string;
  data?: T;
}

function loadableData<T>(loadable: LoadableLike<T>): T | undefined {
  return loadable.state === "hasData" ? loadable.data : undefined;
}

function permissionActionVerb(action: PermissionAction): string {
  return action === "allow"
    ? i18n.t(($) => {
        return $.chat.permissions.allow;
      })
    : i18n.t(($) => {
        return $.chat.permissions.deny;
      });
}

function permissionActionPermissionLabel(
  permission: { name: string } | undefined,
  fallback: string,
): string {
  const permissionName = permission?.name ?? fallback;
  if (permissionName === UNKNOWN_PERMISSION_GRANT) {
    return i18n.t(($) => {
      return $.chat.permissions.otherEndpoints;
    });
  }
  return permissionName;
}

function permissionActionStatusText(
  status: PermissionActionCardStatus,
  action: "allow" | "deny",
): { label: string; className: string } | null {
  if (status.kind === "saved") {
    return action === "allow"
      ? {
          label: i18n.t(($) => {
            return $.chat.permissions.updated;
          }),
          className: "text-green-600",
        }
      : {
          label: i18n.t(($) => {
            return $.chat.permissions.denied;
          }),
          className: "text-destructive",
        };
  }
  if (status.kind === "already-applied") {
    return action === "allow"
      ? {
          label: i18n.t(($) => {
            return $.chat.permissions.alreadyAllowed;
          }),
          className: "text-green-600",
        }
      : {
          label: i18n.t(($) => {
            return $.chat.permissions.alreadyDenied;
          }),
          className: "text-destructive",
        };
  }
  return null;
}

function PermissionActionButton({
  status,
  onClick,
}: {
  status: PermissionActionCardStatus;
  onClick: () => void;
}) {
  const { t } = useTranslation();
  if (status.kind !== "ready" && status.kind !== "saving") {
    return null;
  }

  const saving = status.kind === "saving";
  return (
    <button
      type="button"
      disabled={saving}
      onClick={onClick}
      className="inline-flex h-9 w-full min-w-0 flex-1 items-center justify-center gap-2 rounded-lg border border-border bg-background px-3 text-[0.9375rem] font-medium text-foreground transition-colors hover:bg-state-hover @[640px]:w-auto @[640px]:flex-none"
    >
      {saving && <Loader2 size={15} className="animate-spin" />}
      {saving
        ? t(($) => {
            return $.chat.actions.saving;
          })
        : t(($) => {
            return $.chat.actions.confirm;
          })}
    </button>
  );
}

function PermissionActionTerminalStatus({
  status,
  action,
}: {
  status: PermissionActionCardStatus;
  action: "allow" | "deny";
}) {
  const text = permissionActionStatusText(status, action);
  if (!text) {
    return null;
  }
  return (
    <span className={`shrink-0 text-[0.9375rem] font-medium ${text.className}`}>
      {text.label}
    </span>
  );
}

function PermissionActionInlineStatus({
  status,
  compact = false,
}: {
  status: PermissionActionCardStatus;
  compact?: boolean;
}) {
  const { t } = useTranslation();
  const errorClassName = cn(
    "flex min-w-0 items-center gap-1.5 text-xs font-medium text-destructive",
    !compact && "mt-1",
  );
  const textClassName = compact ? "truncate" : undefined;
  switch (status.kind) {
    case "loading": {
      return (
        <div className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
          <Loader2 size={13} className="animate-spin" />
          <span>
            {t(($) => {
              return $.chat.permissions.checking;
            })}
          </span>
        </div>
      );
    }
    case "load-error": {
      return (
        <div className={errorClassName}>
          <AlertCircle size={13} className="shrink-0" />
          <span className={textClassName}>
            {t(($) => {
              return $.chat.permissions.loadFailed;
            })}
          </span>
        </div>
      );
    }
    case "save-error": {
      return (
        <div className={errorClassName}>
          <AlertCircle size={13} className="shrink-0" />
          <span className={textClassName}>
            {t(($) => {
              return $.chat.permissions.updateFailed;
            })}
          </span>
        </div>
      );
    }
    case "missing-target": {
      return (
        <div className={errorClassName}>
          <AlertCircle size={13} className="shrink-0" />
          <span className={textClassName}>
            {t(($) => {
              return $.chat.permissions.memberNotFound;
            })}
          </span>
        </div>
      );
    }
    case "missing-permission": {
      return (
        <div className={errorClassName}>
          <AlertCircle size={13} className="shrink-0" />
          <span className={textClassName}>
            {t(($) => {
              return $.chat.permissions.unknown;
            })}
          </span>
        </div>
      );
    }
    case "ready":
    case "saving":
    case "saved":
    case "already-applied": {
      return null;
    }
  }
}

function permissionActionHasControls(
  status: PermissionActionCardStatus,
): boolean {
  switch (status.kind) {
    case "loading":
    case "ready":
    case "saving":
    case "saved":
    case "already-applied": {
      return true;
    }
    case "load-error":
    case "save-error":
    case "missing-target":
    case "missing-permission": {
      return false;
    }
  }
}

function isPermissionActionLoading(params: {
  targetLoading: boolean;
  permissionMetadataLoading: boolean;
  userGrantsLoading: boolean;
}): boolean {
  return (
    params.targetLoading ||
    params.permissionMetadataLoading ||
    params.userGrantsLoading
  );
}

function isPermissionActionSaving(params: { grantLoading: boolean }): boolean {
  return params.grantLoading;
}

function isPermissionActionLoadError(params: {
  targetError: boolean;
  permissionMetadataError: boolean;
  userGrantsError: boolean;
}): boolean {
  return (
    params.targetError ||
    params.permissionMetadataError ||
    params.userGrantsError
  );
}

function isPermissionActionAlreadyApplied(params: {
  hasTarget: boolean;
  userGrantPolicy: FirewallPolicyValue | undefined;
  action: "allow" | "deny";
}): boolean {
  if (!params.hasTarget) {
    return false;
  }
  return params.userGrantPolicy === params.action;
}

function findPermissionActionPermission(
  block: PermissionSignals,
  metadata: PlatformConnectorPermissionMetadata | undefined,
) {
  return metadata
    ? (findPermissionInMetadata(metadata, block.permission) ?? undefined)
    : undefined;
}

function permissionActionUserGrantPolicy(
  loadable: LoadableLike<readonly PermissionActionUserGrant[]>,
  block: PermissionSignals,
  metadata: PlatformConnectorPermissionMetadata | undefined,
): FirewallPolicyValue | undefined {
  const grants = loadableData(loadable);
  if (!grants || !metadata) {
    return undefined;
  }
  return resolveUserPermissionGrantPolicy(grants, metadata, block.permission);
}

function permissionActionUserGrant(
  loadable: LoadableLike<readonly PermissionActionUserGrant[]>,
  block: PermissionSignals,
): PermissionActionUserGrant | undefined {
  const grants = loadableData(loadable);
  if (!grants) {
    return undefined;
  }
  return grants.find((grant) => {
    return (
      grant.connectorSlug === block.connectorSlug &&
      grant.permission === block.permission &&
      grant.action === block.action
    );
  });
}

function permissionActionGrantExpiresAt({
  savedGrant,
  savedGrantActive,
  existingGrant,
  existingGrantActive,
  status,
}: {
  savedGrant: PermissionActionUserGrant | null;
  savedGrantActive: boolean;
  existingGrant: PermissionActionUserGrant | undefined;
  existingGrantActive: boolean;
  status: PermissionActionCardStatus;
}): string | null {
  if (savedGrantActive) {
    return savedGrant?.expiresAt ?? null;
  }
  if (existingGrantActive) {
    return existingGrant?.expiresAt ?? null;
  }
  if (status.kind !== "ready") {
    return null;
  }
  return savedGrant?.expiresAt ?? existingGrant?.expiresAt ?? null;
}

function createPermissionActionCardStatus(params: {
  hasTarget: boolean;
  hasPermission: boolean;
  loading: boolean;
  loadError: boolean;
  saving: boolean;
  saveDone: boolean;
  saveError: boolean;
  alreadyApplied: boolean;
}): PermissionActionCardStatus {
  if (params.saving) {
    return { kind: "saving" };
  }
  if (params.saveDone) {
    return { kind: "saved" };
  }
  if (params.loading) {
    return { kind: "loading" };
  }
  if (params.loadError) {
    return { kind: "load-error" };
  }
  if (!params.hasTarget) {
    return { kind: "missing-target" };
  }
  if (!params.hasPermission) {
    return { kind: "missing-permission" };
  }
  if (params.saveError) {
    return { kind: "save-error" };
  }
  if (params.alreadyApplied) {
    return { kind: "already-applied" };
  }
  return { kind: "ready" };
}

function createPermissionActionCardViewState(params: {
  block: PermissionSignals;
  hasTarget: boolean;
  targetLoadableState: string;
  permissionMetadataLoadable: LoadableLike<PlatformConnectorPermissionMetadata | null>;
  userGrantsLoadable: LoadableLike<readonly PermissionActionUserGrant[]>;
  grantLoadableState: string;
  savedGrantActive: boolean;
}) {
  const permissionMetadata =
    params.permissionMetadataLoadable.state === "hasData"
      ? (params.permissionMetadataLoadable.data ?? undefined)
      : undefined;
  const focusedPermission = findPermissionActionPermission(
    params.block,
    permissionMetadata,
  );
  const actionLabel = permissionActionVerb(params.block.action);
  const loading = isPermissionActionLoading({
    targetLoading: params.targetLoadableState === "loading",
    permissionMetadataLoading:
      params.permissionMetadataLoadable.state === "loading",
    userGrantsLoading: params.userGrantsLoadable.state === "loading",
  });
  const loadError = isPermissionActionLoadError({
    targetError: params.targetLoadableState === "hasError",
    permissionMetadataError:
      params.permissionMetadataLoadable.state === "hasError",
    userGrantsError: params.userGrantsLoadable.state === "hasError",
  });
  const saving = isPermissionActionSaving({
    grantLoading: params.grantLoadableState === "loading",
  });
  const saveError = params.grantLoadableState === "hasError";
  const userGrantPolicy = permissionActionUserGrantPolicy(
    params.userGrantsLoadable,
    params.block,
    permissionMetadata,
  );
  const alreadyApplied = isPermissionActionAlreadyApplied({
    hasTarget: params.hasTarget,
    userGrantPolicy,
    action: params.block.action,
  });
  const saveDone =
    params.grantLoadableState === "hasData" && params.savedGrantActive;
  const status = createPermissionActionCardStatus({
    hasTarget: params.hasTarget,
    hasPermission: Boolean(focusedPermission),
    loading,
    loadError,
    saving,
    saveDone,
    saveError,
    alreadyApplied,
  });
  return {
    actionLabel,
    status,
    focusedPermission,
  };
}

function permissionActionExpiryText(
  expiresAt: string | null,
  expirationAvailable: boolean,
): string | null {
  const expiresAtMs = expiresAt ? Date.parse(expiresAt) : Number.NaN;
  const remainingMs = expiresAtMs - now();
  const hourCount = Math.round(remainingMs / (60 * 60 * 1000));
  const dayCount = Math.round(remainingMs / (24 * 60 * 60 * 1000));
  return !expirationAvailable || !Number.isFinite(expiresAtMs)
    ? null
    : remainingMs <= 0
      ? i18n.t(($) => {
          return $.chat.permissions.expired;
        })
      : hourCount > 24
        ? i18n.t(
            ($) => {
              return $.chat.permissions.expiresInDays;
            },
            { count: dayCount },
          )
        : hourCount <= 1
          ? null
          : i18n.t(
              ($) => {
                return $.chat.permissions.expiresInHours;
              },
              {
                count: hourCount,
              },
            );
}

function PermissionActionCardContent({
  signals,
  icon,
  connectorLabel,
  actionLabel,
  permissionName,
  status,
  expirationAvailable,
  expiresIn,
  onExpiresInChange,
  expiresAt,
  onClick,
}: {
  signals: PermissionSignals;
  icon: PlatformConnectorPermissionMetadata["icon"] | undefined;
  connectorLabel: string;
  actionLabel: string;
  permissionName: string;
  status: PermissionActionCardStatus;
  expirationAvailable: boolean;
  expiresIn: UserPermissionGrantExpiresIn;
  onExpiresInChange: (value: UserPermissionGrantExpiresIn) => void;
  expiresAt: string | null;
  onClick: () => void;
}) {
  const { t } = useTranslation();
  const expiryText = permissionActionExpiryText(expiresAt, expirationAvailable);
  const connectorTitle = t(
    ($) => {
      return $.chat.permissions.connectorTitle;
    },
    { connectorName: connectorLabel },
  );
  const actionDescription = t(
    ($) => {
      return $.chat.permissions.actionDescription;
    },
    { action: actionLabel, permissionName },
  );
  const showDurationSelect =
    expirationAvailable &&
    (status.kind === "ready" || status.kind === "saving");
  const showInlineStatus =
    status.kind === "load-error" ||
    status.kind === "save-error" ||
    status.kind === "missing-target" ||
    status.kind === "missing-permission";
  return (
    <div
      data-testid="permission-action-card"
      aria-busy={status.kind === "loading" || status.kind === "saving"}
      className="flex h-full w-full flex-col justify-between gap-3 p-3 text-left @[640px]:flex-row @[640px]:items-center @[640px]:justify-between"
    >
      <div className="flex min-w-0 items-center gap-3">
        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40">
          <ConnectorIcon icon={icon} size={22} />
        </div>
        <div className="min-w-0">
          <div className="truncate text-[0.9375rem] font-medium text-foreground">
            {connectorTitle}
          </div>
          <div className="mt-0.5 truncate text-sm leading-5 text-muted-foreground">
            {actionDescription}
          </div>
          {showInlineStatus ? (
            <PermissionActionInlineStatus status={status} compact />
          ) : (
            expiryText && (
              <div className="truncate text-xs font-medium text-amber-700 dark:text-amber-400">
                {expiryText}
              </div>
            )
          )}
        </div>
      </div>
      {permissionActionHasControls(status) && (
        <div
          data-testid="permission-action-card-controls"
          className="flex min-h-9 w-full shrink-0 flex-row items-center gap-2 @[640px]:w-auto"
        >
          {status.kind === "loading" && (
            <PermissionActionInlineStatus status={status} />
          )}
          {showDurationSelect && (
            <PermissionGrantDurationSelect
              value={expiresIn}
              onValueChange={onExpiresInChange}
              disabled={status.kind === "saving"}
              ariaLabel={t(($) => {
                return $.chat.permissions.duration;
              })}
            />
          )}
          <PermissionActionTerminalStatus
            status={status}
            action={signals.action}
          />
          <PermissionActionButton status={status} onClick={onClick} />
        </div>
      )}
    </div>
  );
}

function PermissionActionCardForTarget({
  signals,
}: {
  signals: PermissionSignals;
}) {
  const targetLoadable = useLoadable(signals.target$);
  const lastUserGrants = useLastLoadable(signals.grants$);
  const currentUserGrants = useLoadable(signals.grants$);
  const userGrantsLoadable =
    currentUserGrants.state === "hasError" ? currentUserGrants : lastUserGrants;
  const hasTarget =
    targetLoadable.state === "hasData" && Boolean(targetLoadable.data);
  const targetLoadableState = targetLoadable.state;
  const pageSignal = useGet(pageSignal$);
  const expirationAvailable = signals.action === "allow";
  const durationScope = `${signals.href}\u0000${signals.expiresIn ?? ""}`;
  const expiresInByScope = useGet(permissionGrantExpiresInByScope$);
  const setExpiresInForScope = useSet(setPermissionGrantExpiresIn$);
  const expiresIn =
    expiresInByScope[durationScope] ??
    signals.expiresIn ??
    DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN;
  const lastPermissionMetadata = useLastLoadable(signals.metadata$);
  const currentPermissionMetadata = useLoadable(signals.metadata$);
  const permissionMetadataLoadable =
    currentPermissionMetadata.state === "hasError"
      ? currentPermissionMetadata
      : lastPermissionMetadata;
  const [grantLoadable, applyGrant] = useLoadableSet(
    applyPermissionAndResumeChat$,
  );
  const savedGrant =
    grantLoadable.state === "hasData" ? grantLoadable.data : null;
  const savedGrantActive = savedGrant
    ? isActiveUserPermissionGrant(savedGrant)
    : false;
  const existingGrant = permissionActionUserGrant(userGrantsLoadable, signals);
  const existingGrantActive = existingGrant
    ? isActiveUserPermissionGrant(existingGrant)
    : false;
  const actionState = createPermissionActionCardViewState({
    block: signals,
    hasTarget,
    targetLoadableState,
    permissionMetadataLoadable,
    userGrantsLoadable,
    grantLoadableState: grantLoadable.state,
    savedGrantActive,
  });
  const permissionMetadata =
    permissionMetadataLoadable.state === "hasData"
      ? permissionMetadataLoadable.data
      : null;
  const grantExpiresAt = permissionActionGrantExpiresAt({
    savedGrant,
    savedGrantActive,
    existingGrant,
    existingGrantActive,
    status: actionState.status,
  });

  return (
    <PermissionActionCardContent
      signals={signals}
      icon={permissionMetadata?.icon}
      connectorLabel={permissionMetadata?.label ?? signals.connectorSlug}
      actionLabel={actionState.actionLabel}
      permissionName={permissionActionPermissionLabel(
        actionState.focusedPermission,
        signals.permission,
      )}
      status={actionState.status}
      expirationAvailable={expirationAvailable}
      expiresIn={expiresIn}
      onExpiresInChange={(value) => {
        setExpiresInForScope(durationScope, value);
      }}
      expiresAt={grantExpiresAt}
      onClick={() => {
        if (actionState.status.kind !== "ready") {
          return;
        }
        detach(
          applyGrant(
            {
              owner: signals.owner,
              connectorSlug: signals.connectorSlug,
              permission:
                actionState.focusedPermission?.name ?? signals.permission,
              action: signals.action,
              ...(expirationAvailable ? { expiresIn } : {}),
            },
            signals,
            pageSignal,
          ),
          Reason.DomCallback,
        );
      }}
    />
  );
}

function PermissionActionCard({ signals }: { signals: PermissionSignals }) {
  return (
    <ChatCard
      data-testid="permission-action-card-shell"
      className={cn("w-full", CHAT_ACTION_CARD_HEIGHT_CLASS)}
    >
      <PermissionActionCardForTarget signals={signals} />
    </ChatCard>
  );
}
