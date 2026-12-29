import { IntegrationActionCard } from "./integration-action-card.tsx";
import { useDesktopFileMenu } from "./desktop-menu.ts";
import { GmailTriggerCard } from "./gmail-trigger-card.tsx";
import { RemoteBatchContent } from "../permission-allow/remote-batch-content.tsx";
import { GmailAttachmentCard } from "./gmail-attachment-card.tsx";
import type { Computed } from "ccstate";
import { isTextPreviewKind } from "../../signals/text-preview.ts";
import { useCardReceipt } from "./use-card-receipt.ts";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import { now } from "../../lib/time.ts";
import { attachmentThumbnailUrl } from "../../signals/attachment-resource-url.ts";
import type { ArtifactSignals } from "../../signals/chat-page/artifact-card-signals.ts";
import type {
  CatalogConnectorSignals,
  ConnectorConfirmationSignals,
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
import type { PlatformConnectorPermissionMetadata } from "../../signals/connector-domain.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  answerPermissionRequest$,
  findPermissionInMetadata,
  resolveUserPermissionGrantPolicy,
} from "../../signals/permission-allow/permission-allow-signals.ts";
import {
  DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN,
  permissionGrantExpiresInByScope$,
  setPermissionGrantExpiresIn$,
  USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS,
} from "../../signals/permission-allow/permission-grant-expiration.ts";
import { isActiveUserPermissionGrant } from "../../signals/user-permission-grants.ts";
import { Reason, detach } from "../../signals/utils.ts";
import type { ImageLoadSignals } from "../../signals/image-load.ts";
import { builtinConnectorCurrentConnectionStatus } from "../../signals/okou-page/settings/connectors.ts";
import { AllowDurationButton } from "./components/allow-duration.tsx";
import { connectedStatusText } from "./components/settings/add-connection-dialog.tsx";
import { ConnectorCard } from "./components/settings/connector-card.tsx";
import { useConnectorAccountLabel } from "./components/settings/use-connector-account-label.ts";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import { ArtifactThumbnailImage } from "./artifact-thumbnail.tsx";
import { AttachmentPreview } from "./attachment-preview.tsx";
import { publicAttachmentUrl } from "./attachment-url";
import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-contracts";
import { Button, Skeleton, buttonVariants, cn } from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { AlertCircle, Coins, Image, Link2, Loader2, Play } from "lucide-react";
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
import { OptionsActionCard } from "./options-action-card.tsx";
import { BrowserAuthorizationCard } from "./browser-authorization-card.tsx";
import {
  PermissionCard,
  PermissionResult,
} from "./components/permission-card.tsx";
import {
  CHAT_ACTION_CARD_HEIGHT_CLASS,
  ChatActionCard,
  ChatActionCardBody,
  ChatActionCardFacts,
} from "./components/chat-action-card.tsx";
import { BankingActionCard } from "./banking-action-card.tsx";
import { WalletActionCard } from "./wallet-action-card.tsx";
import { ConnectorAccountActionCard } from "./connector-account-action-card.tsx";
import { RemoteDeviceApprovalCard } from "./remote-device-approval-card.tsx";
import { SubscriptionResetCard } from "./subscription-reset-card.tsx";
import { MailDraftCard } from "./mail-draft-card.tsx";
import { MailDraftBatchCard } from "./mail-draft-batch-card.tsx";
import { billingStatusAsync$ } from "../../signals/okou-page/billing.ts";

type ChatImagePreviewLinkProps = {
  threadId: string;
  attachment: boolean;
  preview: () => unknown;
  alt: string;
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
            filename: alt,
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
  if (card.kind === "integration-action") {
    return <IntegrationActionCard signals={card.signals} />;
  }
  return renderMarkdownActionCard(card);
}

function renderMarkdownActionCard(
  card: Exclude<
    MarkdownCardRef,
    { kind: "artifact" | "mail-draft-batch" | "integration-action" }
  >,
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
      return card.signals.batch ? (
        <RemoteBatchContent
          signals={card.signals.batch}
          href={card.signals.action.originalUrl}
        />
      ) : (
        <RemoteDeviceApprovalCard signals={card.signals} />
      );
    }
    case "permission-action": {
      return <PermissionActionCard signals={card.signals} />;
    }
    case "permission-batch-action": {
      return (
        <ChatActionCard data-testid="permission-batch-action-card">
          <PermissionBatchContent
            signals={card.signals}
            detailsHref={card.originalUrl}
          />
        </ChatActionCard>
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
    case "gmail-trigger": {
      return <GmailTriggerCard signals={card.signals} />;
    }
    case "gmail-attachment": {
      return <GmailAttachmentCard signals={card.signals} />;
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
    case "options-action": {
      return <OptionsActionCard signals={card.signals} />;
    }
    case "browser-authorization": {
      return <BrowserAuthorizationCard signals={card.signals} />;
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
  attachment = false,
  onPreview,
}: {
  kind: "image" | "video";
  signals: ArtifactSignals;
  filename: string;
  threadId: string;
  preview?: () => unknown;
  attachment?: boolean;
  onPreview: () => void;
}) {
  const { t } = useTranslation();
  const ariaLabel = t(
    ($) => {
      return $.chat.attachments.previewFile;
    },
    { filename },
  );
  if (kind === "image") {
    return (
      <ChatImagePreviewLink
        preview={preview ?? onPreview}
        threadId={threadId}
        attachment={attachment}
        alt={filename}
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
      filename={filename}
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
  const openArtifact = useSet(openMarkdownArtifact$);
  const openPreview = () => {
    detach(
      openArtifact(
        { kind: "artifact", eventId, threadId, signals },
        viewSignal,
      ),
      Reason.DomCallback,
    );
  };
  const menu = useDesktopFileMenu();
  const preview = () => {
    return openArtifact(
      {
        kind: "artifact",
        eventId,
        threadId,
        signals,
        imagePreviewMode: "sidebar",
      },
      viewSignal,
    );
  };
  const display = useLastResolved(signals.descriptor$) ?? signals;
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
        attachment={{
          filename: display.kind === "html" && label ? label : display.filename,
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
  const viewSignal = useViewSignal();
  const accountLabel = useConnectorAccountLabel();
  const catalogItemLoadable = useLastLoadable(signals.catalogItem$);
  const catalogItem =
    catalogItemLoadable.state === "hasData" ? catalogItemLoadable.data : null;
  const connected = useLastResolved(signals.connected$) ?? false;
  const completeLoadable = useLoadable(signals.complete$);
  const complete =
    completeLoadable.state === "hasData" && completeLoadable.data;
  const receipt = useCardReceipt(signals, complete);
  const [activateLoadable, activate] = useLoadableSet(signals.activate$);
  const loading =
    completeLoadable.state === "loading" ||
    activateLoadable.state === "loading";
  if (!catalogItem && catalogItemLoadable.state === "loading") {
    return <ConnectorActionCardSkeleton />;
  }
  if (
    !catalogItem ||
    builtinConnectorCurrentConnectionStatus(catalogItem) === "unavailable"
  ) {
    return <UnavailableActionCard />;
  }

  return (
    <ConnectorCard
      variant="action"
      icon={<ConnectorIcon icon={catalogItem.icon} size={22} />}
      label={catalogItem.label}
      receipt={receipt}
      description={
        catalogItem.connection ? (
          <ChatActionCardFacts
            facts={[
              accountLabel(catalogItem.connection),
              connectedStatusText(catalogItem),
            ]}
          />
        ) : (
          catalogItem.description
        )
      }
      error={
        activateLoadable.state === "hasError" && String(activateLoadable.error)
      }
      reviewPermissions={catalogItem.scopeMismatch}
      connected={connected}
      complete={complete}
      reconnectRequired={
        builtinConnectorCurrentConnectionStatus(catalogItem) ===
        "reconnect-required"
      }
      busy={loading}
      onActivate={() => {
        detach(activate(viewSignal), Reason.DomCallback);
      }}
    />
  );
}

function ExactReconnectConnectorActionCard({
  signals,
}: {
  signals: ExactReconnectConnectorSignals | CustomReconnectConnectorSignals;
}) {
  const receipt = useCardReceipt(signals);
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const status$: Computed<Promise<ReconnectConnectorStatus>> = signals.status$;
  const statusLoadable = useLoadable(status$);
  const status = useLastResolved(status$);
  const [activateLoadable, activate] = useLoadableSet(signals.activate$);
  const accountLabelOf = useConnectorAccountLabel();

  if (statusLoadable.state === "hasError") {
    return (
      <ChatActionCard>
        <ChatActionCardBody
          icon={<AlertCircle size={22} className="text-muted-foreground" />}
          title={t(($) => {
            return $.chat.connectorAccountApproval.accountFallback;
          })}
          error={t(($) => {
            return $.chat.connectorAccountApproval.loadFailed;
          })}
        />
      </ChatActionCard>
    );
  }
  if (!status) {
    return <ConnectorActionCardSkeleton />;
  }
  if (status.kind === "unavailable") {
    return <UnavailableActionCard />;
  }

  const connector = status.connector;
  const connectorLabel =
    "displayName" in connector ? connector.displayName : connector.label;
  const accountLabel = accountLabelOf(status.account);
  const connectionState = status.account.scopeMismatch
    ? t(($) => {
        return $.connectors.card.updatePermissions;
      })
    : status.account.connectionStatus === "connected"
      ? t(($) => {
          return $.connectors.card.connected;
        })
      : t(($) => {
          return $.connectors.accounts.reconnectRequired;
        });
  return (
    <ConnectorCard
      variant="action"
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
      receipt={receipt}
      connected={
        status.account.connectionStatus === "connected" &&
        !status.account.scopeMismatch
      }
      reviewPermissions={status.account.scopeMismatch}
      error={
        activateLoadable.state === "hasError" && String(activateLoadable.error)
      }
      complete={false}
      reconnectRequired
      busy={activateLoadable.state === "loading"}
      onActivate={() => {
        detach(activate(viewSignal), Reason.DomCallback);
      }}
    />
  );
}

function CustomConnectorActionCard({
  signals,
}: {
  signals: CustomConnectorSignals;
}) {
  const viewSignal = useViewSignal();
  const accountLabel = useConnectorAccountLabel();
  const connectorLoadable = useLastLoadable(signals.status$);
  const status =
    connectorLoadable.state === "hasData" ? connectorLoadable.data : null;
  const connector = status?.connector;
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
    return <UnavailableActionCard />;
  }

  return (
    <ConnectorCard
      variant="action"
      icon={
        <CustomConnectorIcon
          id={connector.id}
          iconDataUrl={connector.iconDataUrl}
          displayName={connector.displayName}
          size={22}
        />
      }
      label={connector.displayName}
      description={status?.account ? accountLabel(status.account) : undefined}
      error={
        activateLoadable.state === "hasError" && String(activateLoadable.error)
      }
      connected={status?.connected === true}
      complete={complete}
      reconnectRequired={
        status?.account?.connectionStatus === "reconnect-required"
      }
      busy={loading}
      onActivate={() => {
        detach(activate(viewSignal), Reason.DomCallback);
      }}
    />
  );
}

function ConnectorConfirmationIcon({
  signals,
}: {
  signals: ConnectorConfirmationSignals;
}) {
  const icon = useLoadable(signals.icon$);
  if (icon.state === "loading") {
    return <ConnectorIcon icon={undefined} size={22} />;
  }
  if (icon.state === "hasError" || !icon.data) {
    return <Link2 size={22} aria-hidden />;
  }
  return typeof icon.data === "string" ? (
    <span className="relative inline-flex shrink-0 [&:has(img[hidden])>svg]:block">
      <ConnectorIcon icon={connectorCatalogIcon(icon.data)} size={22} />
      <Link2 className="absolute inset-0 hidden" size={22} aria-hidden />
    </span>
  ) : (
    <CustomConnectorIcon
      id={icon.data.id}
      iconDataUrl={icon.data.iconDataUrl}
      displayName={icon.data.displayName}
      size={22}
    />
  );
}

function ConnectorConfirmationCard({
  signals,
}: {
  signals: ConnectorConfirmationSignals;
}) {
  const { t } = useTranslation();
  return (
    <ChatActionCard
      data-slot="connector-card"
      data-testid="connector-action-card"
    >
      <ChatActionCardBody
        icon={<ConnectorConfirmationIcon signals={signals} />}
        title={t(($) => {
          return $.chat.connectorConfirmation.title;
        })}
        description={t(($) => {
          return $.chat.connectorConfirmation.description;
        })}
      >
        <a
          href={signals.originalUrl}
          target="_blank"
          rel="noopener noreferrer"
          className={cn(buttonVariants(), "shrink-0 px-3")}
        >
          {t(($) => {
            return $.connectors.actions.connect;
          })}
        </a>
      </ChatActionCardBody>
    </ChatActionCard>
  );
}

function ConnectorActionCard({ signals }: { signals: ConnectorSignals }) {
  return (
    <div
      data-testid="connector-action-card-shell"
      className={cn("w-full", CHAT_ACTION_CARD_HEIGHT_CLASS)}
    >
      {signals.kind === "oauth-confirmation" ? (
        <ConnectorConfirmationCard signals={signals} />
      ) : signals.kind === "catalog" ? (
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

type PermissionAction = "allow" | "deny";

type PermissionActionCardStatus =
  | { kind: "loading" }
  | { kind: "error"; label: string }
  | { kind: "save-error"; label: string }
  | { kind: "ready" }
  | { kind: "saving" }
  | { kind: "applied"; label: string };

function permissionActionVerb(action: PermissionAction): string {
  return action === "allow"
    ? i18n.t(($) => {
        return $.chat.permissions.allow;
      })
    : i18n.t(($) => {
        return $.chat.permissions.deny;
      });
}

function permissionActionPermissionLabel(permissionName: string): string {
  if (permissionName === UNKNOWN_PERMISSION_GRANT) {
    return i18n.t(($) => {
      return $.chat.permissions.otherEndpoints;
    });
  }
  return permissionName;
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

function usePermissionActionState(signals: PermissionSignals) {
  const target = useLoadable(signals.target$);
  // useLastLoadable retains the settled result during refresh and publishes errors.
  const grantsRead = useLastLoadable(signals.grants$);
  const metadataRead = useLastLoadable(signals.metadata$);
  const metadataState = useLoadableState(signals.metadata$);
  const grantsState = useLoadableState(signals.grants$);
  const [save, applyGrant] = useLoadableSet(answerPermissionRequest$);

  const readStates = new Set([
    target.state,
    grantsRead.state,
    metadataRead.state,
  ]);
  const grants = grantsRead.state === "hasData" ? grantsRead.data : undefined;
  const metadata = metadataRead.state === "hasData" ? metadataRead.data : null;
  const saved = save.state === "hasData" ? save.data : null;
  const existing = grants?.find((grant) => {
    return (
      grant.connectorSlug === signals.connectorSlug &&
      grant.permission === signals.permission &&
      grant.action === signals.action
    );
  });
  const savedActive = saved && isActiveUserPermissionGrant(saved);
  const existingActive = existing && isActiveUserPermissionGrant(existing);

  function getStatus(): PermissionActionCardStatus {
    if (save.state === "loading") {
      return { kind: "saving" };
    }
    if (savedActive) {
      return {
        kind: "applied",
        label: i18n.t(($) => {
          return signals.action === "allow"
            ? $.chat.permissions.allowed
            : $.chat.permissions.blocked;
        }),
      };
    }
    if (readStates.has("loading")) {
      return { kind: "loading" };
    }
    if (readStates.has("hasError")) {
      return {
        kind: "error",
        label: i18n.t(($) => {
          return $.chat.permissions.loadFailed;
        }),
      };
    }
    if (target.state !== "hasData" || !target.data) {
      return {
        kind: "error",
        label: i18n.t(($) => {
          return $.chat.permissions.memberNotFound;
        }),
      };
    }
    if (!metadata || !findPermissionInMetadata(metadata, signals.permission)) {
      return {
        kind: "error",
        label: i18n.t(($) => {
          return $.chat.permissions.unknown;
        }),
      };
    }
    if (save.state === "hasError") {
      return {
        kind: "save-error",
        label: i18n.t(($) => {
          return $.chat.permissions.updateFailed;
        }),
      };
    }
    if (
      grants &&
      resolveUserPermissionGrantPolicy(grants, metadata, signals.permission) ===
        signals.action
    ) {
      return {
        kind: "applied",
        label: i18n.t(($) => {
          return signals.action === "allow"
            ? $.chat.permissions.allowed
            : $.chat.permissions.blocked;
        }),
      };
    }
    return { kind: "ready" };
  }

  const status = getStatus();
  function grantExpiry() {
    if (savedActive) {
      return saved.expiresAt;
    }
    if (existingActive) {
      return existing.expiresAt;
    }
    return status.kind === "ready"
      ? (saved?.expiresAt ?? existing?.expiresAt ?? null)
      : null;
  }

  const refreshing = metadataState === "loading" || grantsState === "loading";
  return { status, expiresAt: grantExpiry(), metadata, refreshing, applyGrant };
}

function PermissionActionEditor({
  signals,
  metadata,
  refreshing,
  saving,
  applyGrant,
}: {
  signals: PermissionSignals;
  metadata: PlatformConnectorPermissionMetadata;
  refreshing: boolean;
  saving: boolean;
  applyGrant: ReturnType<typeof usePermissionActionState>["applyGrant"];
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const durationScope =
    signals.callbackIds?.clientEventId ??
    `${signals.href}\u0000${signals.expiresIn ?? ""}`;
  const expiresInByScope = useGet(permissionGrantExpiresInByScope$);
  const selectDuration = useSet(setPermissionGrantExpiresIn$);
  const duration =
    expiresInByScope[durationScope] ??
    signals.expiresIn ??
    DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN;

  const answer = (expiresIn?: UserPermissionGrantExpiresIn) => {
    if (saving || refreshing) {
      return;
    }
    detach(
      applyGrant(
        durationScope,
        {
          owner: signals.owner,
          metadata,
          permission: signals.permission,
          action: signals.action,
          ...(expiresIn ? { expiresIn } : {}),
        },
        signals,
        viewSignal,
      ),
      Reason.DomCallback,
    );
  };
  if (signals.action === "deny") {
    return (
      <Button
        type="button"
        className="px-3"
        disabled={saving || refreshing}
        pending={saving}
        onClick={() => {
          answer();
        }}
      >
        {t(($) => {
          return $.chat.permissions.block;
        })}
      </Button>
    );
  }
  return (
    <AllowDurationButton
      options={USER_PERMISSION_GRANT_EXPIRES_IN_OPTIONS}
      value={duration}
      disabled={saving || refreshing}
      pending={saving}
      select={(value) => {
        selectDuration(durationScope, value);
      }}
      allow={answer}
    />
  );
}

function OperationDetails({
  operation,
  reason,
}: {
  readonly operation: string;
  readonly reason: PermissionSignals["reason"];
}) {
  const { t } = useTranslation();
  return (
    <>
      {operation && <code className="wrap-anywhere">{operation}</code>}
      {reason && <p className="wrap-anywhere">{reason}</p>}
      <p className="text-muted-foreground">
        {t(($) => {
          return $.chat.elicitation.grantScope;
        })}
      </p>
    </>
  );
}

function PermissionActionCard({ signals }: { signals: PermissionSignals }) {
  const { t } = useTranslation();
  const { status, expiresAt, metadata, refreshing, applyGrant } =
    usePermissionActionState(signals);
  const receipt = useCardReceipt(signals, status.kind === "applied");
  const error =
    status.kind === "error" || (status.kind === "save-error" && !receipt)
      ? status
      : null;
  const expiryText = error
    ? null
    : permissionActionExpiryText(expiresAt, signals.action === "allow");
  const actionDescription = t(
    ($) => {
      return $.chat.permissions.actionDescription;
    },
    {
      action: permissionActionVerb(signals.action),
      permissionName: permissionActionPermissionLabel(signals.permission),
    },
  );
  // Say what the permission does. Its identifier is only a fallback.
  const permission =
    metadata && findPermissionInMetadata(metadata, signals.permission);
  const connectorName = metadata?.label ?? signals.connectorSlug;
  const description = permission?.description || actionDescription;
  const operation = [signals.method, signals.path].filter(Boolean).join(" ");
  const summary = (
    <ChatActionCardFacts
      facts={[
        description,
        operation,
        signals.reason,
        t(($) => {
          return $.chat.elicitation.grantScopeSummary;
        }),
      ]}
    />
  );
  const expiry = expiryText && (
    <span className="text-amber-700 dark:text-amber-400">{expiryText}</span>
  );
  return (
    <PermissionCard
      testId="permission-action-card-shell"
      busy={status.kind === "loading" || status.kind === "saving"}
      icon={metadata?.icon}
      connectorName={connectorName}
      deny={signals.action === "deny"}
      description={
        expiry ? (
          <span className="flex items-center gap-1">
            <span className="truncate">{summary}</span>
            <span className="shrink-0">· {expiry}</span>
          </span>
        ) : (
          summary
        )
      }
      details={
        <>
          <p className="font-medium">{connectorName}</p>
          <p>{description}</p>
          <OperationDetails operation={operation} reason={signals.reason} />
          {expiry}
        </>
      }
      error={
        error && <ChatActionCardFacts facts={[error.label, description]} />
      }
    >
      {receipt ? (
        <span role="status" className="shrink-0 text-sm text-muted-foreground">
          {receipt}
        </span>
      ) : (
        !error && (
          <div
            data-testid="permission-action-card-controls"
            className="flex min-h-9 items-center justify-end gap-2"
          >
            {status.kind === "loading" ? (
              <div className="flex items-center gap-1.5 text-sm text-muted-foreground">
                <Loader2 size={14} className="animate-spin" />
                <span>
                  {t(($) => {
                    return $.chat.permissions.checking;
                  })}
                </span>
              </div>
            ) : status.kind === "applied" ? (
              <PermissionResult allowed={signals.action === "allow"}>
                {status.label}
              </PermissionResult>
            ) : (
              metadata && (
                <PermissionActionEditor
                  signals={signals}
                  metadata={metadata}
                  refreshing={refreshing}
                  saving={status.kind === "saving"}
                  applyGrant={applyGrant}
                />
              )
            )}
          </div>
        )
      )}
    </PermissionCard>
  );
}
