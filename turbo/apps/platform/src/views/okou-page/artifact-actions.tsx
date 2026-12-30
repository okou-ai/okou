import { AttachmentDownloadProgress } from "./attachment-download-progress.tsx";
import type { Command } from "ccstate";
import {
  GOOGLE_WORKSPACE_MIME_TYPES,
  googleWorkspaceConversion,
  isGoogleWorkspaceMimeType,
  type GoogleDriveUploadMode,
  type GoogleWorkspaceConversionTarget,
  type GoogleWorkspaceTarget,
} from "@okouai/core/google-workspace-conversion";
import { isShareableArtifactReference } from "../../signals/artifact-sharing.ts";
import { ArtifactShareMenu, ShareIconButton } from "./artifact-share-menu.tsx";
import { HostedSiteShareMenu } from "./hosted-site-share-menu.tsx";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../../signals/hosted-site-url-changes.ts";
import { isHostedSiteUrl } from "../../signals/chat-page/parse-body-blocks.ts";
import type { ReactElement, ReactNode } from "react";
import {
  ChevronLeft,
  ChevronRight,
  Download,
  Loader2,
  RotateCcw,
  Share2,
} from "lucide-react";
import {
  PanelAction,
  Button,
  type ButtonProps,
  cn,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  TooltipHint,
  BrandGoogleDocs,
  BrandGoogleDrive,
  BrandGoogleSheets,
  BrandGoogleSlides,
} from "@okouai/ui";
import type {
  ChatThreadArtifactFile,
  ChatThreadArtifactGoogleDriveRecovery,
} from "@okouai/api-contracts/contracts/chat-threads";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { captureArtifactAction } from "../../lib/posthog.ts";
import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { authenticatedWebFile } from "../../lib/message-url.ts";
import type { PlatformConnectorAccountMutationIntent } from "../../signals/connector-domain.ts";
import { downloadAttachment$ } from "../../signals/attachment-download.ts";
import { downloadMarkdownArtifact$ } from "../../signals/chat-page/markdown-artifact-export.ts";
import { artifactPaywallLocked$ } from "../../signals/okou-page/artifact-paywall.ts";
import { ProBadge } from "./components/model-provider-picker.tsx";
import {
  artifactDriveCatalog,
  artifactPanelMenu$,
  setArtifactPanelMenu$,
} from "../../signals/artifact-preview-actions.ts";
import { artifactOpenInGoogleDrive$ } from "../../signals/external/feature-switch.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { lightboxUrl$ } from "../../signals/okou-page/attachment-chips.ts";
import { detach, isAbortError, Reason } from "../../signals/utils.ts";
import {
  syncArtifactAndRefresh$,
  googleDriveArtifactOperation$,
} from "../../signals/chat-page/artifact-google-drive-sync.ts";
import { getOnlyAvailableCatalogBrowserAuthMethodDetail } from "../../signals/okou-page/settings/connectors.ts";
import { connectArtifactGoogleDrive$ } from "../../signals/okou-page/settings/connector-connect-continuation.ts";
import { copyAttachmentLinkToClipboard } from "./attachment-url.ts";
import type { ZoomableImageControls } from "./zoomable-image-canvas.tsx";
import type { ArtifactKind } from "../../signals/chat-page/artifact-card-signals.ts";

function siteSlugFromUrl(value: string): string | null {
  if (!URL.canParse(value)) {
    return null;
  }
  const slug = new URL(value).hostname.split(".")[0];
  return slug && slug.length > 0 ? slug : null;
}

function htmlDownloadFilename(filename: string, url: string): string {
  const trimmed = filename.trim();
  const candidate =
    siteSlugFromUrl(trimmed) ??
    (trimmed === url ? siteSlugFromUrl(url) : null) ??
    trimmed;
  const pathSafe = candidate.replace(/[\\/]/g, "-").trim();
  const withoutHtml = pathSafe.replace(/\.(?:html?|xhtml)$/iu, "");
  const base =
    withoutHtml === pathSafe ? pathSafe.replace(/\.[^/.]+$/u, "") : withoutHtml;
  return `${base || siteSlugFromUrl(url) || "site"}.html`;
}

function artifactDownloadFilename(
  artifactKind: ChatThreadArtifactFile["artifactKind"] | undefined,
  filename: string,
  url: string,
): string {
  return artifactKind === "hosted-site" || artifactKind === "presentation-html"
    ? htmlDownloadFilename(filename, url)
    : filename;
}

export type ArtifactDownloadSyncTarget = {
  readonly readOwner$?: Command<AbortSignal | undefined, []>;
  readonly accountReady: boolean;
  readonly threadId: string;
  readonly disconnected: boolean;
  readonly artifactId: string;
  readonly connectionId: string | undefined;
  readonly filename: string;
  readonly recovery: ChatThreadArtifactGoogleDriveRecovery | undefined;
  readonly synced:
    | Extract<ChatThreadArtifactFile["googleDriveSync"], { status: "synced" }>
    | undefined;
};

export function artifactSidebarSyncTarget(params: {
  threadId?: string | undefined;
  file: Pick<
    ChatThreadArtifactFile,
    "artifactId" | "filename" | "googleDriveConnectionId" | "googleDriveSync"
  >;
}): ArtifactDownloadSyncTarget | undefined {
  const { file } = params;
  const artifactId = file.artifactId;
  if (!artifactId || !params.threadId) {
    return undefined;
  }
  const sync = file.googleDriveSync;
  return {
    accountReady: sync !== undefined && sync.status !== "disconnected",
    threadId: params.threadId,
    disconnected: sync?.status === "disconnected",
    recovery: sync?.status === "disconnected" ? sync.recovery : undefined,
    artifactId,
    connectionId: file.googleDriveConnectionId,
    filename: file.filename,
    synced: sync?.status === "synced" ? sync : undefined,
  };
}

async function shareArtifactUrl(url: string): Promise<void> {
  await copyAttachmentLinkToClipboard(url);
}

export function ArtifactActionTooltip({
  children,
  label,
}: {
  children: ReactElement;
  label: string;
}) {
  const trigger = (children.props as { disabled?: boolean }).disabled ? (
    <span className="inline-flex">{children}</span>
  ) : (
    children
  );
  return (
    <TooltipHint delay={200} side="bottom" render={trigger}>
      <p className="text-xs">{label}</p>
    </TooltipHint>
  );
}

export function ArtifactShareButton({
  shareUrl,
  surface,
  ariaLabel,
  className,
  onOpenChange,
  url,
}: {
  shareUrl: string | null | undefined;
  surface: "dialog" | "sidebar" | "hover-card";
  ariaLabel?: string;
  className?: string;
  onOpenChange?: (open: boolean) => void;
  url: string;
}) {
  const { t } = useTranslation();
  const label =
    ariaLabel ??
    t(($) => {
      return $.artifacts.actions.share;
    });
  if (isShareableArtifactReference(url)) {
    return (
      <ArtifactShareMenu
        url={url}
        surface={surface}
        ariaLabel={label}
        className={className}
        onOpenChange={onOpenChange}
      />
    );
  }
  if (!shareUrl) {
    return <ShareIconButton ariaLabel={label} className={className} />;
  }
  if (isHostedSiteUrl(shareUrl)) {
    return (
      <HostedSiteShareMenu
        url={url}
        surface={surface}
        ariaLabel={label}
        className={className}
        onOpenChange={onOpenChange}
      />
    );
  }
  return (
    <PanelAction
      onClick={() => {
        detach(
          shareArtifactUrl(shareUrl),
          Reason.DomCallback,
          "artifact share",
        );
      }}
      aria-label={label}
      className={cn("shrink-0", className)}
    >
      <Share2 />
    </PanelAction>
  );
}

function useGoogleDriveAvailability(
  syncTarget: ArtifactDownloadSyncTarget | undefined,
  enabled: boolean,
) {
  const operationFor = useGet(googleDriveArtifactOperation$);
  const openInDrive = useGet(artifactOpenInGoogleDrive$);
  const completedOperation = syncTarget ? operationFor(syncTarget) : undefined;
  const recovery = completedOperation?.recovery ?? syncTarget?.recovery;
  const accountReady = completedOperation?.recovery
    ? false
    : completedOperation?.ready === true || syncTarget?.accountReady === true;
  const { slug, item$: catalogItem$ } = artifactDriveCatalog(
    enabled && !accountReady,
    recovery,
  );
  const catalogItemLoadable = useLoadable(catalogItem$);
  const lastCatalogItem = useLastResolved(catalogItem$);
  const catalogItem =
    catalogItemLoadable.state === "hasData"
      ? catalogItemLoadable.data
      : catalogItemLoadable.state === "loading"
        ? lastCatalogItem
        : undefined;
  const googleDriveConnector = catalogItem?.slug === slug ? catalogItem : null;
  const googleDriveAuthMethod =
    googleDriveConnector === null
      ? null
      : getOnlyAvailableCatalogBrowserAuthMethodDetail(googleDriveConnector);
  return {
    googleDriveAuthMethod,
    googleDriveConnector,
    googleDriveReady: accountReady,
    pendingAction: resolveGoogleDrivePendingAction(recovery),
    scopeRequired: completedOperation?.recovery !== undefined,
    openInDrive,
    uploads: completedOperation?.uploads,
    googleDriveConnectionId: completedOperation
      ? completedOperation.connectionId
      : syncTarget?.connectionId,
  };
}

function useGoogleDriveMenuLabels(target?: GoogleWorkspaceConversionTarget) {
  const { t } = useTranslation();
  return {
    synced: t(($) => {
      return $.artifacts.googleDrive.synced;
    }),
    upload:
      target === "document"
        ? t(($) => {
            return $.artifacts.googleDrive.uploadDocs;
          })
        : target === "spreadsheet"
          ? t(($) => {
              return $.artifacts.googleDrive.uploadSheets;
            })
          : t(($) => {
              return $.artifacts.googleDrive.upload;
            }),
  };
}

const GOOGLE_WORKSPACE_ICONS = {
  document: BrandGoogleDocs,
  spreadsheet: BrandGoogleSheets,
  presentation: BrandGoogleSlides,
} satisfies Record<GoogleWorkspaceTarget, typeof BrandGoogleSlides>;

function GoogleDriveMenuIcon({
  target,
}: {
  target?: GoogleWorkspaceTarget | undefined;
}) {
  const Icon = target ? GOOGLE_WORKSPACE_ICONS[target] : BrandGoogleDrive;
  return <Icon size={14} />;
}

function GoogleDriveDisabledMenuItem({
  kind,
  muted = false,
  target,
  original = false,
}: {
  kind: "connect" | "synced" | "upload";
  muted?: boolean;
  target?: GoogleWorkspaceConversionTarget | undefined;
  original?: boolean;
}) {
  const { t } = useTranslation();
  const labels = useGoogleDriveMenuLabels(target);
  const text =
    kind === "connect" && !target && !original
      ? t(($) => {
          return $.artifacts.googleDrive.connect;
        })
      : kind === "synced"
        ? labels.synced
        : labels.upload;
  return (
    <DropdownMenuItem className={muted ? "text-muted-foreground" : ""} disabled>
      <GoogleDriveMenuIcon target={target} />
      {text}
    </DropdownMenuItem>
  );
}

type GoogleDrivePendingAction =
  | {
      readonly kind: "connect";
      readonly account: PlatformConnectorAccountMutationIntent;
    }
  | { readonly kind: "unavailable" };

function resolveGoogleDrivePendingAction(
  recovery: ChatThreadArtifactGoogleDriveRecovery | undefined,
): GoogleDrivePendingAction {
  if (recovery) {
    switch (recovery.action) {
      case "connect": {
        return {
          kind: "connect",
          account: { intent: "add" },
        };
      }
      case "reconnect": {
        return {
          kind: "connect",
          account: {
            intent: "reconnect",
            connectionId: recovery.connectionId,
          },
        };
      }
      case "unavailable": {
        return { kind: "unavailable" };
      }
    }
  }
  return { kind: "unavailable" };
}

function useGoogleDriveMenuAction(
  syncTarget: ArtifactDownloadSyncTarget | undefined,
  surface: "dialog" | "page" | "hover_card",
) {
  const [syncOperation, syncArtifact] = useLoadableSet(syncArtifactAndRefresh$);
  const viewSignal = useViewSignal();
  const lightbox = useGet(lightboxUrl$);
  const actionSignal =
    surface === "dialog" ? lightbox?.ownerSignal : viewSignal;
  const [connectionOperation, connectGoogleDrive] = useLoadableSet(
    connectArtifactGoogleDrive$,
  );

  const syncOrConnect = (
    availability: ReturnType<typeof useGoogleDriveAvailability>,
    mode: GoogleDriveUploadMode,
  ) => {
    if (!syncTarget || !actionSignal) {
      return;
    }
    if (availability.googleDriveReady) {
      detach(
        syncArtifact(
          {
            threadId: syncTarget.threadId,
            artifactId: syncTarget.artifactId,
            connectionId: availability.googleDriveConnectionId,
            recoveryAtStart: syncTarget.recovery,
            filename: syncTarget.filename,
            mode,
          },
          actionSignal,
        ),
        Reason.DomCallback,
        "artifact google drive sync",
      );
      return;
    }
    const action = availability.pendingAction;
    if (action.kind === "unavailable") {
      return;
    }
    if (
      !availability.googleDriveConnector ||
      !availability.googleDriveAuthMethod
    ) {
      return;
    }
    detach(
      connectGoogleDrive(
        {
          connect: {
            connectorSlug: availability.googleDriveConnector.slug,
            method: availability.googleDriveAuthMethod,
            origin: availability.scopeRequired
              ? {
                  kind: "artifact-drive-reconnect",
                  threadId: syncTarget.threadId,
                  artifactId: syncTarget.artifactId,
                }
              : {
                  kind: "artifact-drive-sync",
                  threadId: syncTarget.threadId,
                  artifactId: syncTarget.artifactId,
                  filename: syncTarget.filename,
                  recoveryAtStart: syncTarget.recovery,
                  mode,
                },
            options: {
              account: action.account,
              recoveryConnector: availability.googleDriveConnector,
              connectorIcon: availability.googleDriveConnector.icon,
              connectorLabel: availability.googleDriveConnector.label,
            },
          },
          readOwner$: syncTarget.readOwner$,
        },
        actionSignal,
      ),
      Reason.DomCallback,
      "artifact google drive connect sync",
    );
  };
  return {
    syncOrConnect,
    syncing: syncOperation.state === "loading",
    connecting: connectionOperation.state === "loading",
  };
}

type GoogleDriveCompletedAction =
  | { readonly kind: "synced" }
  | {
      readonly kind: "open";
      readonly target?: GoogleWorkspaceTarget;
      readonly url: string;
    };

function originalDriveAction(
  url: string | null | undefined,
): GoogleDriveCompletedAction {
  return url ? { kind: "open", url } : { kind: "synced" };
}

function googleDriveCompletedAction(
  syncTarget: ArtifactDownloadSyncTarget,
  target: GoogleWorkspaceConversionTarget | undefined,
  { openInDrive, uploads }: ReturnType<typeof useGoogleDriveAvailability>,
): GoogleDriveCompletedAction | null {
  const { synced } = syncTarget;
  if (!target) {
    if (!openInDrive) {
      return synced?.originalUploaded ? { kind: "synced" } : null;
    }
    if (uploads?.original) {
      return originalDriveAction(uploads.original.webViewLink);
    }
    if (!synced?.originalUploaded) {
      return null;
    }
    return originalDriveAction(
      isGoogleWorkspaceMimeType(synced.mimeType)
        ? synced.originalWebViewLink
        : synced.webViewLink,
    );
  }
  const imported = uploads?.google;
  if (imported?.mimeType === GOOGLE_WORKSPACE_MIME_TYPES[target]) {
    if (!imported.webViewLink) {
      throw new Error("Converted Google file is missing its editor URL");
    }
    return { kind: "open", target, url: imported.webViewLink };
  }
  return synced?.mimeType === GOOGLE_WORKSPACE_MIME_TYPES[target] &&
    synced.webViewLink
    ? { kind: "open", target, url: synced.webViewLink }
    : null;
}

function primaryOwnsDriveRecovery(
  syncTarget: ArtifactDownloadSyncTarget | undefined,
  target: GoogleWorkspaceConversionTarget | undefined,
  availability: ReturnType<typeof useGoogleDriveAvailability>,
): boolean {
  return (
    availability.scopeRequired &&
    (!syncTarget ||
      googleDriveCompletedAction(syncTarget, target, availability) === null)
  );
}

function GoogleDriveCompletedMenuItem({
  action,
}: {
  action: GoogleDriveCompletedAction;
}) {
  const { t } = useTranslation();
  if (action.kind === "synced") {
    return <GoogleDriveDisabledMenuItem kind="synced" />;
  }
  return (
    <DropdownMenuItem
      render={<a href={action.url} target="_blank" rel="noopener noreferrer" />}
    >
      <GoogleDriveMenuIcon target={action.target} />
      {action.target === "document"
        ? t(($) => {
            return $.artifacts.googleDrive.openDocs;
          })
        : action.target === "spreadsheet"
          ? t(($) => {
              return $.artifacts.googleDrive.openSheets;
            })
          : action.target === "presentation"
            ? t(($) => {
                return $.artifacts.googleDrive.openSlides;
              })
            : t(($) => {
                return $.artifacts.googleDrive.openDrive;
              })}
    </DropdownMenuItem>
  );
}

function GoogleDriveConnectMenuItem({
  availability,
  onClick,
  target,
  uploadLabel,
}: {
  availability: ReturnType<typeof useGoogleDriveAvailability>;
  onClick: () => void;
  target?: GoogleWorkspaceConversionTarget | undefined;
  uploadLabel: string | undefined;
}) {
  const { t } = useTranslation();
  const { googleDriveAuthMethod, googleDriveConnector, pendingAction } =
    availability;
  return (
    <DropdownMenuItem
      disabled={
        pendingAction.kind === "unavailable" ||
        (pendingAction.kind === "connect" &&
          (!googleDriveConnector || !googleDriveAuthMethod))
      }
      onClick={onClick}
    >
      <GoogleDriveMenuIcon target={target} />
      {availability.scopeRequired
        ? t(($) => {
            return $.artifacts.googleDrive.reconnect;
          })
        : (uploadLabel ??
          t(($) => {
            return $.artifacts.googleDrive.connect;
          }))}
    </DropdownMenuItem>
  );
}

function GoogleDriveMenuItem({
  syncTarget,
  availability,
  surface,
  target,
  original = false,
  syncing,
  connecting,
  onSyncOrConnect,
}: {
  syncTarget?: ArtifactDownloadSyncTarget;
  availability: ReturnType<typeof useGoogleDriveAvailability>;
  surface: "dialog" | "page" | "hover_card";
  target?: GoogleWorkspaceConversionTarget | undefined;
  original?: boolean;
  syncing: boolean;
  connecting: boolean;
  onSyncOrConnect: ReturnType<typeof useGoogleDriveMenuAction>["syncOrConnect"];
}) {
  const { t } = useTranslation();
  const syncOrConnect = () => {
    captureArtifactAction({
      action: "google_drive_sync",
      surface,
      target: target ?? "file",
    });
    onSyncOrConnect(availability, target ? "google" : "original");
  };
  const labels = useGoogleDriveMenuLabels(target);
  const { googleDriveReady } = availability;

  if (!syncTarget) {
    return (
      <GoogleDriveDisabledMenuItem
        kind="upload"
        target={target}
        original={original}
      />
    );
  }

  const completed = googleDriveCompletedAction(
    syncTarget,
    target,
    availability,
  );
  if (completed) {
    return <GoogleDriveCompletedMenuItem action={completed} />;
  }

  if (syncing) {
    return (
      <DropdownMenuItem disabled>
        <Loader2 size={14} className="animate-spin" />
        {t(($) => {
          return $.artifacts.googleDrive.syncingArtifact;
        })}
      </DropdownMenuItem>
    );
  }

  if (connecting) {
    return (
      <GoogleDriveDisabledMenuItem
        kind={syncTarget.disconnected ? "connect" : "upload"}
        muted={syncTarget.disconnected}
        target={target}
        original={original}
      />
    );
  }

  if (googleDriveReady) {
    return (
      <DropdownMenuItem onClick={syncOrConnect}>
        <GoogleDriveMenuIcon target={target} />
        {labels.upload}
      </DropdownMenuItem>
    );
  }

  return (
    <GoogleDriveConnectMenuItem
      availability={availability}
      onClick={syncOrConnect}
      target={target}
      uploadLabel={target || original ? labels.upload : undefined}
    />
  );
}

export function useArtifactPanelMenu(menu: "download" | "more") {
  const active = useGet(artifactPanelMenu$);
  const change = useSet(setArtifactPanelMenu$);
  return {
    open: active === menu,
    onOpenChange: (open: boolean) => {
      change(menu, open);
    },
  };
}

export function ArtifactMenuLoading() {
  const { t } = useTranslation();
  return (
    <span
      role="status"
      className="block px-2 py-1.5 text-sm text-muted-foreground"
    >
      {t(($) => {
        return $.artifacts.catalog.loading;
      })}
    </span>
  );
}

type ArtifactDownloadMenuProps = {
  open?: boolean;
  ariaLabel?: string;
  artifactKind?: ChatThreadArtifactFile["artifactKind"];
  className?: string;
  contentType?: string | undefined;
  previewKind?: ArtifactKind | undefined;
  filename: string;
  iconSize?: ButtonProps["iconSize"];
  onOpenChange?: (open: boolean) => void;
  showGoogleDriveAction?: boolean;
  syncTarget?: ArtifactDownloadSyncTarget;
  surface?: "dialog" | "page" | "hover_card";
  url: string;
};

function useArtifactDriveMenu({
  filename,
  showGoogleDriveAction,
  syncTarget,
  surface,
}: Pick<ArtifactDownloadMenuProps, "filename" | "syncTarget"> &
  Required<
    Pick<ArtifactDownloadMenuProps, "showGoogleDriveAction" | "surface">
  >) {
  const workspaceTarget = googleWorkspaceConversion(filename)?.target;
  const primary = useGoogleDriveMenuAction(syncTarget, surface);
  const original = useGoogleDriveMenuAction(syncTarget, surface);
  const availability = useGoogleDriveAvailability(
    syncTarget,
    showGoogleDriveAction,
  );
  return (
    <>
      {showGoogleDriveAction &&
        syncTarget?.synced?.mimeType ===
          GOOGLE_WORKSPACE_MIME_TYPES.presentation &&
        syncTarget.synced.webViewLink && (
          <GoogleDriveCompletedMenuItem
            action={{
              kind: "open",
              target: "presentation",
              url: syncTarget.synced.webViewLink,
            }}
          />
        )}
      {showGoogleDriveAction && (
        <GoogleDriveMenuItem
          syncTarget={syncTarget}
          availability={availability}
          surface={surface}
          target={workspaceTarget}
          syncing={primary.syncing}
          connecting={primary.connecting}
          onSyncOrConnect={primary.syncOrConnect}
        />
      )}
      {showGoogleDriveAction &&
        workspaceTarget &&
        !primaryOwnsDriveRecovery(
          syncTarget,
          workspaceTarget,
          availability,
        ) && (
          <GoogleDriveMenuItem
            syncTarget={syncTarget}
            availability={availability}
            surface={surface}
            original
            syncing={original.syncing}
            connecting={original.connecting}
            onSyncOrConnect={original.syncOrConnect}
          />
        )}
    </>
  );
}

type MarkdownArtifactExportFormat = "pdf" | "docx";

function MarkdownArtifactExportItem({
  format,
  onExport,
  pending,
  paywallLocked,
}: {
  readonly format: MarkdownArtifactExportFormat;
  readonly onExport: () => void;
  readonly pending: boolean;
  readonly paywallLocked: boolean;
}): ReactElement {
  const { t } = useTranslation();
  const label = t(
    ($) => {
      return $.artifacts.actions.downloadMarkdownAs;
    },
    { format: format.toUpperCase() },
  );
  return (
    <DropdownMenuItem
      aria-label={label}
      aria-busy={pending || undefined}
      disabled={pending}
      onClick={onExport}
    >
      {pending ? (
        <Loader2 size={20} className="animate-spin" />
      ) : (
        <Download size={14} />
      )}
      {label}
      {paywallLocked && (
        <span className="ml-auto">
          <ProBadge />
        </span>
      )}
    </DropdownMenuItem>
  );
}

function MarkdownArtifactExportItems({
  docxPending,
  onExport,
  pdfPending,
  paywallLocked,
}: {
  readonly docxPending: boolean;
  readonly onExport: (format: MarkdownArtifactExportFormat) => void;
  readonly pdfPending: boolean;
  readonly paywallLocked: boolean;
}): ReactElement {
  return (
    <>
      <MarkdownArtifactExportItem
        format="pdf"
        pending={pdfPending}
        paywallLocked={paywallLocked}
        onExport={() => {
          onExport("pdf");
        }}
      />
      <MarkdownArtifactExportItem
        format="docx"
        pending={docxPending}
        paywallLocked={paywallLocked}
        onExport={() => {
          onExport("docx");
        }}
      />
    </>
  );
}

function ArtifactDownloadMenuItem({
  onDownload,
  pending,
  paywallLocked,
}: {
  readonly onDownload: () => void;
  readonly pending: boolean;
  readonly paywallLocked: boolean;
}): ReactElement {
  const { t } = useTranslation();
  return (
    <DropdownMenuItem disabled={pending} onClick={onDownload}>
      {pending ? (
        <Loader2 size={14} className="animate-spin" />
      ) : (
        <Download size={14} />
      )}
      {t(($) => {
        return $.artifacts.actions.download;
      })}
      {paywallLocked && (
        <span className="ml-auto">
          <ProBadge />
        </span>
      )}
    </DropdownMenuItem>
  );
}

function useMarkdownArtifactExport(
  surface: NonNullable<ArtifactDownloadMenuProps["surface"]>,
  filename: string,
  url: string,
  signal: AbortSignal,
) {
  const [pdfExportLoadable, exportMarkdownPdf] = useLoadableSet(
    downloadMarkdownArtifact$,
  );
  const [docxExportLoadable, exportMarkdownDocx] = useLoadableSet(
    downloadMarkdownArtifact$,
  );
  const startMarkdownExport = (format: MarkdownArtifactExportFormat) => {
    captureArtifactAction({ action: "markdown_export", surface, format });
    const exportArtifact =
      format === "pdf" ? exportMarkdownPdf : exportMarkdownDocx;
    detach(
      exportArtifact({ filename, url, format }, signal),
      Reason.DomCallback,
      `markdown artifact ${format} export`,
    );
  };
  return {
    start: startMarkdownExport,
    pdfPending: pdfExportLoadable.state === "loading",
    docxPending: docxExportLoadable.state === "loading",
    failed:
      !signal.aborted &&
      [pdfExportLoadable, docxExportLoadable].some((operation) => {
        return operation.state === "hasError" && !isAbortError(operation.error);
      }),
  };
}

export function ArtifactDownloadMenu({
  ariaLabel,
  artifactKind,
  className,
  contentType,
  previewKind,
  filename,
  iconSize,
  open,
  onOpenChange,
  showGoogleDriveAction = true,
  syncTarget,
  surface = "page",
  url: sourceUrl,
}: ArtifactDownloadMenuProps) {
  const { t } = useTranslation();
  const url = currentHostedSiteUrl(sourceUrl, useGet(hostedSiteUrlChanges$));
  const label =
    ariaLabel ??
    t(($) => {
      return $.artifacts.actions.downloadOptions;
    });
  const [downloadLoadable, downloadAttachment] =
    useLoadableSet(downloadAttachment$);
  const viewSignal = useViewSignal();
  const lightbox = useGet(lightboxUrl$);
  const markdownExportSignal =
    surface === "dialog" ? (lightbox?.ownerSignal ?? viewSignal) : viewSignal;
  const markdown = useMarkdownArtifactExport(
    surface,
    filename,
    url,
    markdownExportSignal,
  );
  const paywallLocked =
    useLastResolved(artifactPaywallLocked$) === true &&
    !authenticatedWebFile(url);
  const downloadPending = downloadLoadable.state === "loading";
  const menuBusy =
    downloadPending || markdown.pdfPending || markdown.docxPending;
  const downloadName = artifactDownloadFilename(artifactKind, filename, url);
  const drive = useArtifactDriveMenu({
    filename,
    showGoogleDriveAction,
    syncTarget,
    surface,
  });
  const startDownload = () => {
    captureArtifactAction({
      action: "download",
      surface,
      artifact_type: artifactDownloadType({
        filename: downloadName,
        contentType,
        artifactKind,
        previewKind,
      }),
    });
    detach(
      downloadAttachment({ filename: downloadName, url }, viewSignal),
      Reason.DomCallback,
      "artifact download",
    );
  };
  return (
    <DropdownMenu open={open} onOpenChange={onOpenChange}>
      {downloadLoadable.state === "hasError" && (
        <span role="alert" className="max-w-56 text-xs text-destructive">
          {t(($) => {
            return $.artifacts.toasts.downloadFailed;
          })}
        </span>
      )}
      {previewKind === "markdown" && markdown.failed && (
        <span role="alert" className="max-w-56 text-xs text-destructive">
          {t(($) => {
            return $.artifacts.actions.markdownExportFailed;
          })}
        </span>
      )}
      <ArtifactActionTooltip label={label}>
        <DropdownMenuTrigger
          aria-label={label}
          aria-busy={menuBusy || undefined}
          disabled={downloadPending}
          render={
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              iconSize={iconSize}
              highlightWhenOpen
              className={className}
            />
          }
        >
          {downloadPending ? (
            <AttachmentDownloadProgress
              label={label}
              url={url}
              className={iconSize === "md" ? "size-4.5" : undefined}
            />
          ) : menuBusy ? (
            <Loader2 className="animate-spin" />
          ) : (
            <Download />
          )}
        </DropdownMenuTrigger>
      </ArtifactActionTooltip>
      <DropdownMenuContent align="end" sideOffset={6} className="w-56">
        <ArtifactDownloadMenuItem
          onDownload={startDownload}
          pending={downloadPending}
          paywallLocked={paywallLocked}
        />
        {previewKind === "markdown" && (
          <MarkdownArtifactExportItems
            docxPending={markdown.docxPending}
            onExport={markdown.start}
            pdfPending={markdown.pdfPending}
            paywallLocked={paywallLocked}
          />
        )}
        {drive}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

// ---------------------------------------------------------------------------
// Image artifact controls shared by the thread sidebar and the lightbox dialog.
// ---------------------------------------------------------------------------

export type ArtifactImageNavigationActions = {
  readonly keyboardOnly?: boolean;
  readonly onNext?: () => void;
  readonly onPrevious?: () => void;
};

export function ArtifactImageNavigationControls({
  navigation,
  testIdPrefix,
}: {
  navigation?: ArtifactImageNavigationActions;
  testIdPrefix: string;
}) {
  const { t } = useTranslation();
  if (
    navigation?.keyboardOnly ||
    (!navigation?.onPrevious && !navigation?.onNext)
  ) {
    return null;
  }

  return (
    <>
      {navigation.onPrevious && (
        <Button
          showTooltip
          type="button"
          onClick={navigation.onPrevious}
          data-image-navigation="previous"
          aria-label={t(($) => {
            return $.artifacts.actions.previousImage;
          })}
          data-testid={`${testIdPrefix}-previous-image`}
          variant="quiet"
          size="icon-lg"
          className="absolute left-4 top-1/2 z-10 -translate-y-1/2 rounded-full border border-border/60 bg-background/90 text-foreground shadow-lg backdrop-blur-sm [&_svg]:size-[22px]"
        >
          <ChevronLeft size={22} />
        </Button>
      )}
      {navigation.onNext && (
        <Button
          showTooltip
          type="button"
          onClick={navigation.onNext}
          data-image-navigation="next"
          aria-label={t(($) => {
            return $.artifacts.actions.nextImage;
          })}
          data-testid={`${testIdPrefix}-next-image`}
          variant="quiet"
          size="icon-lg"
          className="absolute right-4 top-1/2 z-10 -translate-y-1/2 rounded-full border border-border/60 bg-background/90 text-foreground shadow-lg backdrop-blur-sm [&_svg]:size-[22px]"
        >
          <ChevronRight size={22} />
        </Button>
      )}
    </>
  );
}

const ARTIFACT_IMAGE_ZOOM_STEP_CLASS =
  "flex h-5 w-5 items-center justify-center rounded-md text-sm leading-none transition-colors hover:bg-state-hover hover:text-foreground disabled:pointer-events-none disabled:opacity-40";

function ArtifactImageZoomButton({
  children,
  className,
  disabled,
  label,
  showTooltip,
  onClick,
  testId,
}: {
  children: ReactNode;
  className: string;
  disabled?: boolean;
  label: string;
  showTooltip: boolean;
  onClick: () => void;
  testId: string;
}) {
  const button = (
    <button
      type="button"
      onClick={onClick}
      disabled={disabled}
      className={className}
      aria-label={label}
      data-testid={testId}
    >
      {children}
    </button>
  );
  return showTooltip ? (
    <ArtifactActionTooltip label={label}>{button}</ArtifactActionTooltip>
  ) : (
    button
  );
}

export function ArtifactImageZoomControls({
  controls,
  showTooltip = true,
  placement = "top",
  testIdPrefix,
}: {
  controls: ZoomableImageControls;
  /** Disable floating hints when restoring lightbox focus must not open one. */
  showTooltip?: boolean;
  /**
   * Fullscreen puts the exit control in the top-right corner, and it is the
   * only way back out, so zoom yields that corner rather than sharing it.
   */
  placement?: "top" | "bottom";
  testIdPrefix: string;
}) {
  const { t } = useTranslation();
  return (
    <div
      className={cn(
        "absolute right-4 z-10 flex items-center gap-2 rounded-lg bg-background/95 px-2.5 py-1.5 text-muted-foreground shadow-sm backdrop-blur-sm",
        placement === "bottom" ? "bottom-4" : "top-4",
      )}
      data-testid={`${testIdPrefix}-image-zoom-controls`}
    >
      <ArtifactImageZoomButton
        className={ARTIFACT_IMAGE_ZOOM_STEP_CLASS}
        disabled={!controls.canZoomOut}
        label={t(($) => {
          return $.artifacts.actions.zoomOut;
        })}
        showTooltip={showTooltip}
        onClick={controls.zoomOut}
        testId={`${testIdPrefix}-image-zoom-out`}
      >
        -
      </ArtifactImageZoomButton>
      <span
        className="min-w-10 text-center text-xs font-medium tabular-nums text-foreground"
        data-testid={`${testIdPrefix}-image-zoom-level`}
      >
        {Math.round(controls.zoom * 100)}%
      </span>
      <ArtifactImageZoomButton
        className={ARTIFACT_IMAGE_ZOOM_STEP_CLASS}
        disabled={!controls.canZoomIn}
        label={t(($) => {
          return $.artifacts.actions.zoomIn;
        })}
        showTooltip={showTooltip}
        onClick={controls.zoomIn}
        testId={`${testIdPrefix}-image-zoom-in`}
      >
        +
      </ArtifactImageZoomButton>
      <ArtifactImageZoomButton
        className="flex h-5 w-5 items-center justify-center rounded-md transition-colors hover:bg-state-hover hover:text-foreground"
        label={t(($) => {
          return $.artifacts.actions.resetZoom;
        })}
        showTooltip={showTooltip}
        onClick={controls.resetZoom}
        testId={`${testIdPrefix}-image-reset-zoom`}
      >
        <RotateCcw size={15} />
      </ArtifactImageZoomButton>
    </div>
  );
}
