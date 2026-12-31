import { sidebarRouter } from "../../signals/route.ts";
import { ViewLifetime } from "@okouai/ui/components/ui/view-lifetime";
import { workspaceModeEnabled$ } from "../../signals/external/feature-switch.ts";
import { RemoteSharingDialog } from "./remote-sharing.tsx";
import { directoryFullscreen$ } from "../../signals/okou-page/workspace-directory-panel.ts";
import { directoryPanel$ } from "../../signals/okou-page/workspace-directory.ts";
import { WorkspaceConnectorPickerDialog } from "./workspace-connector-picker.tsx";
import { WorkspaceSidebar } from "./workspace-sidebar.tsx";
import { DirectoryPanel } from "./workspace-directory-panel.tsx";
import { sidebarViewport } from "../../signals/remote-viewport.ts";
import { DeviceDirectoryActions } from "./remote-device-directory.tsx";
import { imagePreviewMode$ } from "../../signals/image-preview-mode.ts";
import { artifactDetailPreview } from "../../signals/artifacts-page/artifact-catalog-preview.ts";
import { imagePreviewRequested$ } from "../../signals/artifacts-page/artifact-location.ts";
import { closeArtifactCatalogPreview$ } from "../../signals/artifacts-page/artifact-catalog-signals.ts";
import {
  useClosePanel,
  useTogglePanelFullscreen,
} from "./use-panel-actions.ts";
import { ArtifactCatalogSidebar } from "../artifacts-page/artifact-catalog-sidebar.tsx";
import { artifactCatalogSidebar } from "../../signals/artifacts-page/artifact-catalog-instance.ts";
import {
  toolPanel$,
  emptyTarget$,
  toolAttachment$,
} from "../../signals/chat-page/tool-panel.ts";
import {
  mailListPanel$,
  mailPanelTarget$,
} from "../../signals/chat-page/mail-panel.ts";
import { ThreadMailButton, MailListPanel } from "./thread-mail.tsx";
import { MailPanel, ThreadPanelSlot } from "./thread-panel.tsx";
import { remotePanel$ } from "../../signals/remote-node.ts";
import {
  panelStartOpen$,
  sideChatId$,
} from "../../signals/chat-page/panel-location.ts";
import { WorkspacePanelStart } from "./workspace-panel-start.tsx";
import { ImagePanel } from "./image-panel.tsx";
import {
  imageFullscreen$,
  toggleImageFullscreen$,
  imageGallery$,
  imageLocation$,
  selectGalleryEntry,
} from "../../signals/chat-page/image-panel.ts";
import { RemoteNodeSidebar } from "./remote-node-sidebar.tsx";
import { ChatShareHeaderControls } from "./chat-share-selection-controls.tsx";
import { ProjectDialogs } from "../projects/project-dialogs.tsx";
import { ConnectorAccessManagementDialog } from "./components/settings/connector-access-management-dialog.tsx";
import { ConnectorAccountDialogs } from "./connector-account-dialogs.tsx";
import { PersonalSubscriptionDialogs } from "./subscription-linking.tsx";
import {
  closeWorkspacePanel$,
  threadPanelLayoutRootRef$,
} from "../../signals/chat-page/panel-coordinator.ts";
import { canUseMainTabs$ } from "../../signals/chat-page/main-tabs.ts";
import { MainTabs } from "./main-tabs.tsx";
import { ChatPageActions, ChatPageHeader } from "./chat-page-layout.tsx";
import { PageFrame, type WorkspacePanel } from "./page-frame.tsx";
import type { ReactNode } from "react";
import { useGet, useSet, useLastLoadable, useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Share2, UserPlus } from "lucide-react";
import type { RouteKey } from "../../signals/route-paths.ts";
import { Button, cn, Dialog, DialogContent } from "@okouai/ui";
import {
  ChatListColumn,
  SidebarReveal,
  Sidebar,
  ThreeColumnSearchDialogContainer,
} from "./sidebar.tsx";
import {
  AutomationMenuButton,
  ChatThreadHeaderTitle,
  WorkspaceChatActions,
  ChatThreadFeedbackSlot,
  SideChatPanel,
  ThreadAutomationsSidebarSlot,
  SettledChatThreadActions,
} from "./chat-thread-page.tsx";

import {
  currentLeftThread$,
  currentRightThread$,
} from "../../signals/chat-page/chat-thread-panes.ts";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";

import { queuePanelOpen$ } from "../../signals/queue-page/queue-panel-state.ts";
import { WorkflowWebhookUpgradeDialog } from "../workflows-page/workflow-webhook-upgrade-dialog.tsx";
import { QueuePlanUpgradeDialog } from "../queue-page/queue-plan-upgrade-dialog.tsx";
import { QueuePanel } from "../queue-page/queue-panel.tsx";
import {
  isChatRoute,
  macWorkspaceTitlebar$,
} from "../../signals/okou-page/nav.ts";
import { activeRoute$ } from "../../signals/active-route.ts";
import { mobileBreadcrumb$ } from "../../signals/okou-page/mobile-breadcrumb.ts";
import { Link } from "../router/link.tsx";
import { isOrgAdmin$ } from "../../signals/org.ts";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { settingsDialogSessionActive$ } from "../../signals/okou-page/settings/settings-dialog-session.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { CustomConnectorDirectoryDialogs } from "./components/settings/custom-connectors-panel.tsx";
import { SettingsDialogMount } from "./components/settings/settings-dialog.tsx";
import {
  InstallBanner,
  IosInstallModal,
} from "../pwa-install/install-banner.tsx";
import { WorkspaceLoadNotice } from "../startup-feedback.tsx";
import { ChatShortcutHelpDialog } from "./chat-shortcut-help-dialog.tsx";
import { ConcurrencyConfirmDialog } from "./components/org-manage/org-billing-tab.tsx";
import { CreditPurchaseConfirmDialog } from "./components/org-manage/credit-purchase-confirm-dialog.tsx";
import { SubscriptionPurchaseConfirmDialog } from "./components/org-manage/subscription-purchase-confirm-dialog.tsx";
import { lightboxUrl$ } from "../../signals/okou-page/attachment-chips.ts";
import { AttachmentLightbox } from "./attachment-chips.tsx";
import { DriveReviewDialog } from "./drive-review-dialog.tsx";
import { MarkdownTableConnectionDialog } from "../components/markdown-table.tsx";
import { skillImportDialogOpen$ } from "../../signals/skill-import/skill-import-dialog.ts";
import { SkillImportDialog } from "../skill-import/skill-import-dialog.tsx";
import { paletteColorTheme$ } from "../../signals/theme.ts";
import { MobileChatThreadMoreMenu } from "./chat-thread-header-actions.tsx";

import { ChatHeaderIconButton } from "./chat-header-icon-button.tsx";
import { ChatResourcesButton } from "./chat-resources.tsx";
import {
  homeDirectory$,
  mobileChatViewport$,
} from "../../signals/okou-page/pwa-navigation.ts";
import {
  PwaBackToChats,
  PwaBackToParent,
  PwaBottomNavigation,
} from "./pwa-navigation.tsx";
import { ChatThreadDialogs } from "./sidebar-threads.tsx";
import { ChatForwardDialogMount } from "./chat-feedback-selection.tsx";

function ThreadComposerDialogs({ thread }: { thread: ChatPanelSignals }) {
  return (
    <>
      <ChatThreadFeedbackSlot thread={thread} />
      <ChatForwardDialogMount feedback={thread.feedback} />
    </>
  );
}

function ThreadComposerDialogsMount() {
  const left = useGet(currentLeftThread$);
  const right = useGet(currentRightThread$);

  return (
    <>
      {left && <ThreadComposerDialogs key={left.threadId} thread={left} />}
      {right && right !== left && (
        <ThreadComposerDialogs key={right.threadId} thread={right} />
      )}
    </>
  );
}

function InviteButtonLeaf() {
  const isAdminLoadable = useLastLoadable(isOrgAdmin$);
  const isAdmin = isAdminLoadable.state === "hasData" && isAdminLoadable.data;
  const openSettings = useSet(openSettingsDialogAt$);
  const pageSignal = useGet(pageSignal$);
  const { t } = useTranslation();
  if (!isAdmin) {
    return null;
  }
  return (
    <Button
      type="button"
      onClick={() => {
        detach(openSettings("people", pageSignal), Reason.DomCallback);
      }}
      variant="quiet"
      size="sm"
      className="shrink-0 gap-1.5"
    >
      <UserPlus size={14} />
      {t(($) => {
        return $.appShell.sidebar.mobile.invite;
      })}
    </Button>
  );
}

function useCurrentThread() {
  const leftThread = useGet(currentLeftThread$);
  const rightThread = useGet(currentRightThread$);
  return leftThread ?? rightThread;
}

function MobileResourcesButtonLeaf() {
  const thread = useCurrentThread();

  if (!thread) {
    return null;
  }

  return <ChatResourcesButton thread={thread} />;
}

function MobileAutomationButtonLeaf() {
  const thread = useCurrentThread();
  const { t } = useTranslation();

  if (!thread) {
    return null;
  }

  return (
    <AutomationMenuButton
      thread={thread}
      ariaLabel={t(($) => {
        return $.appShell.sidebar.mobile.openAutomations;
      })}
    />
  );
}

function MobileShareButtonInner({
  thread,
  largeTarget = false,
}: {
  thread: ChatPanelSignals;
  largeTarget?: boolean;
}) {
  const { t } = useTranslation();
  const phase = useGet(thread.sharing.phase$);
  const start = useSet(thread.sharing.start$);
  const pageSignal = useGet(pageSignal$);
  if (phase !== "idle") {
    return null;
  }
  return (
    <ChatHeaderIconButton
      thread={thread}
      icon={<Share2 />}
      label={t(($) => {
        return $.chat.sharing.start;
      })}
      largeTarget={largeTarget}
      usage={{
        kind: "action",
        onClick: () => {
          detach(
            start(pageSignal),
            Reason.DomCallback,
            "start shared thread selection",
          );
        },
      }}
    />
  );
}

function MobileShareButtonLeaf() {
  const thread = useCurrentThread();
  return thread ? <MobileShareButtonInner thread={thread} /> : null;
}

function MobileSharingOverlayInner({ thread }: { thread: ChatPanelSignals }) {
  const phase = useGet(thread.sharing.phase$);
  if (phase === "idle") {
    return null;
  }
  return (
    <div className="absolute inset-0 z-20 flex items-center justify-between gap-2 bg-background px-4">
      <ChatShareHeaderControls sharing={thread.sharing} />
    </div>
  );
}

function MobileSharingOverlayLeaf() {
  const thread = useCurrentThread();
  return thread ? <MobileSharingOverlayInner thread={thread} /> : null;
}

function MobileChatThreadActions({ thread }: { thread: ChatPanelSignals }) {
  const phase = useGet(thread.sharing.phase$);
  if (phase !== "idle") {
    return null;
  }
  return (
    <div className="flex shrink-0 items-center gap-0.5">
      <MobileShareButtonInner thread={thread} largeTarget />
      <ThreadMailButton thread={thread} largeTarget />
      <ChatResourcesButton thread={thread} largeTarget />
      <MobileChatThreadMoreMenu thread={thread} />
    </div>
  );
}

function MobileTopBarActions({ activeId }: { activeId: RouteKey | null }) {
  const thread = useCurrentThread();
  if (activeId === "computers") {
    return <DeviceDirectoryActions />;
  }
  if (activeId === "chat" && thread) {
    return (
      <SettledChatThreadActions thread={thread}>
        <MobileChatThreadActions thread={thread} />
      </SettledChatThreadActions>
    );
  }
  const inChatRoute = isChatRoute(activeId);
  const showInviteFallback = inChatRoute && activeId !== "chat";
  return (
    <>
      {inChatRoute && thread && (
        <SettledChatThreadActions thread={thread}>
          <MobileShareButtonLeaf />
          <MobileAutomationButtonLeaf />
          <MobileResourcesButtonLeaf />
        </SettledChatThreadActions>
      )}
      {showInviteFallback && <InviteButtonLeaf />}
    </>
  );
}

function MobileTopBar() {
  const breadcrumbLoadable = useLastLoadable(mobileBreadcrumb$);
  const breadcrumb =
    breadcrumbLoadable.state === "hasData" ? breadcrumbLoadable.data : null;

  const activeId = useGet(activeRoute$);
  const thread = useCurrentThread();

  return (
    <div className="relative md:hidden shrink-0 flex items-center min-h-12 px-3 gap-2 bg-background border-b border-border/50 z-10">
      <MobileSharingOverlayLeaf />
      {isChatRoute(activeId) ? <PwaBackToChats /> : <PwaBackToParent />}
      {activeId === "chat" ? (
        <div className="flex-1 min-w-0">
          {thread && <ChatThreadHeaderTitle thread={thread} />}
        </div>
      ) : breadcrumb ? (
        <div className="flex-1 min-w-0 flex items-center gap-2 min-w-0">
          <div className="flex items-center gap-2 min-w-0">
            <div className="text-sm font-medium text-foreground flex items-center gap-1 min-w-0">
              {breadcrumb.sectionPath ? (
                <Link
                  pathname={breadcrumb.sectionPath}
                  className={cn(
                    "hover:opacity-70 no-underline text-inherit",
                    activeId === "computers" && "truncate",
                  )}
                >
                  {breadcrumb.section}
                </Link>
              ) : (
                <span>{breadcrumb.section}</span>
              )}
              {breadcrumb.name && (
                <>
                  <span className="text-foreground/30 select-none">/</span>
                  <span className="truncate" data-testid="breadcrumb-name">
                    {breadcrumb.name}
                  </span>
                </>
              )}
            </div>
          </div>
        </div>
      ) : (
        <div className="flex-1" />
      )}
      <MobileTopBarActions activeId={activeId} />
    </div>
  );
}

function AttachmentLightboxMount() {
  const lightboxUrl = useGet(lightboxUrl$);
  return lightboxUrl ? <AttachmentLightbox /> : null;
}

/** Mounted only while open, so a closed dialog costs the shell nothing. */
function SkillImportDialogMount() {
  const open = useGet(skillImportDialogOpen$);
  // Settings nests its own, so closing the import leaves Settings open.
  const inSettings = useGet(settingsDialogSessionActive$);
  return open && !inSettings ? <SkillImportDialog /> : null;
}

export function Workspace({
  children,
  chat: hasList,
}: {
  children: ReactNode;
  chat: boolean;
}) {
  const panel = useWorkspacePanel();
  const sidebarSignal = sidebarRouter.useSignal();
  const unified = useGet(workspaceModeEnabled$);
  return (
    <PageLayout
      sidebar={
        unified ? (
          sidebarSignal && (
            <ViewLifetime value={sidebarSignal}>
              <WorkspaceSidebar />
            </ViewLifetime>
          )
        ) : hasList ? (
          <ChatListColumn />
        ) : undefined
      }
      panel={panel}
    >
      {children}
    </PageLayout>
  );
}
function ImagePreviewDialog({
  children,
  filename,
  fullscreen,
  onRestore,
  onClose,
}: {
  children: ReactNode;
  filename: string | undefined;
  fullscreen: boolean;
  onRestore: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Dialog
      open
      onOpenChange={(open, details) => {
        if (!open && fullscreen && details.reason === "escape-key") {
          details.cancel();
          onRestore();
          return;
        }
        if (!open) {
          onClose();
        }
      }}
    >
      <DialogContent
        data-image-preview-dialog
        aria-label={
          filename === undefined
            ? t(($) => {
                return $.artifacts.sidebar.singularTitle;
              })
            : t(
                ($) => {
                  return $.artifacts.preview.dialogLabel;
                },
                { filename },
              )
        }
        showCloseButton={false}
        initialFocus={() => {
          // The gallery may still be resolving when Base UI requests focus.
          const dialog = document.querySelector<HTMLElement>(
            "[data-image-preview-dialog]",
          );
          return (
            dialog?.querySelector<HTMLElement>(
              "[data-image-navigation-owner]",
            ) ?? dialog
          );
        }}
        maxWidth={1120}
        height={720}
        surface="canvas"
        mode={fullscreen ? "fullscreen" : "windowed"}
        scrollable={false}
        contentClassName="flex flex-col gap-0 p-0"
      >
        {children}
      </DialogContent>
    </Dialog>
  );
}

function imageDialogPanel(
  content: ReactNode,
  filename: string | undefined,
  fullscreen: boolean,
  onRestore: () => void,
  onClose: () => void,
): WorkspacePanel {
  return {
    open: true,
    overlay: true,
    content: (
      <ImagePreviewDialog
        onRestore={onRestore}
        filename={filename}
        fullscreen={fullscreen}
        onClose={onClose}
      >
        {content}
      </ImagePreviewDialog>
    ),
  };
}

function useGalleryPanel(dialog: boolean) {
  const location = useGet(imageLocation$);
  const fullscreen = useGet(imageFullscreen$);
  const restore = useSet(toggleImageFullscreen$);
  const gallery = useLoadable(
    dialog && location ? imageGallery$ : emptyTarget$,
  );
  const close = useClosePanel(closeWorkspacePanel$);
  if (location) {
    const current =
      gallery.state === "hasData" && gallery.data
        ? selectGalleryEntry(gallery.data, location.imageId).current
        : undefined;
    const content = <ImagePanel location={location} />;
    return dialog
      ? imageDialogPanel(content, current?.filename, fullscreen, restore, close)
      : { open: true, fullscreen, content };
  }
  return undefined;
}

function usePanelImage(dialog: boolean) {
  const requested = useGet(imagePreviewRequested$);
  const tools = useGet(toolPanel$);
  const attachment = useLoadable(toolAttachment$);
  const detail = useLoadable(
    dialog
      ? (tools?.panel.artifactCatalog.selectedArtifactDetail$ ??
          artifactCatalogSidebar.detail$)
      : emptyTarget$,
  );
  const ref =
    attachment.state === "hasData" && attachment.data
      ? attachment.data
      : detail.state === "hasData" && detail.data
        ? artifactDetailPreview(detail.data)
        : undefined;
  if (!ref) {
    // Keep one surface while the details load, refresh or turn out missing.
    return requested ? { filename: undefined } : undefined;
  }
  return ref.kind === "image" ? { filename: ref.filename } : undefined;
}

function useImageDialogPanel(panel: WorkspacePanel) {
  const dialog = useGet(imagePreviewMode$) === "dialog";
  const gallery = useGalleryPanel(dialog);
  const tools = useGet(toolPanel$);
  const image = usePanelImage(dialog);
  const library = useGet(artifactCatalogSidebar.open$);
  const libraryFullscreen = useGet(artifactCatalogSidebar.fullscreen$);
  const restore = useTogglePanelFullscreen(
    library || !tools
      ? artifactCatalogSidebar.toggleFullscreen$
      : tools.panel.toggleFullscreen$,
  );
  const closeArtifact = useClosePanel(
    library
      ? closeArtifactCatalogPreview$
      : (tools?.panel.close$ ?? closeWorkspacePanel$),
  );
  if (gallery) {
    return gallery;
  }
  if (!dialog || !panel.open || !image) {
    return panel;
  }
  return imageDialogPanel(
    panel.content,
    image.filename,
    library ? libraryFullscreen : Boolean(panel.fullscreen),
    restore,
    closeArtifact,
  );
}

function useWorkspacePanel(): WorkspacePanel {
  const tools = useGet(toolPanel$);
  const target = useGet(tools?.panel.target$ ?? emptyTarget$);
  const fullscreen = useGet(tools?.panel.fullscreen$ ?? emptyTarget$) ?? false;
  const library = useGet(artifactCatalogSidebar.open$);
  const libraryFullscreen = useGet(artifactCatalogSidebar.fullscreen$);
  const list = useGet(mailListPanel$);
  const mail = useGet(mailPanelTarget$);

  const node = useGet(remotePanel$);
  const nodeFullscreen = useGet(sidebarViewport.active$);
  const close = useClosePanel(closeWorkspacePanel$);

  const chat = useGet(sideChatId$);
  const queue = useGet(queuePanelOpen$);
  const start = useGet(panelStartOpen$);
  const directory = useGet(directoryPanel$);
  const directoryFullscreen = useGet(directoryFullscreen$);
  if (directory) {
    return {
      open: true,
      fullscreen: directoryFullscreen,
      content: <DirectoryPanel type={directory} onClose={close} />,
    };
  }
  if (start) {
    return {
      open: true,
      content: <WorkspacePanelStart onClose={close} />,
      // The guide takes over the toggle immediately, even on the first open.
      animateEntry: false,
    };
  }
  if (library) {
    return {
      open: true,
      fullscreen: libraryFullscreen,
      content: <ArtifactCatalogSidebar />,
      animateEntry: false,
    };
  }
  if (list) {
    return {
      open: true,
      content: <MailListPanel key={list.threadId} thread={list} />,
    };
  }
  if (tools && target) {
    return {
      open: true,
      fullscreen,
      content:
        target.type === "automations" ? (
          <ThreadAutomationsSidebarSlot key={tools.threadId} thread={tools} />
        ) : (
          <ThreadPanelSlot
            key={tools.threadId}
            thread={tools}
            target={target}
          />
        ),
    };
  }
  if (mail) {
    return {
      open: true,
      content: <MailPanel target={mail} />,
    };
  }
  if (queue) {
    return { open: true, content: <QueuePanel /> };
  }
  if (chat) {
    return { open: true, content: <SideChatPanel /> };
  }
  if (node) {
    return {
      open: true,
      fullscreen: nodeFullscreen,
      content: (
        <RemoteNodeSidebar
          key={JSON.stringify([node.deviceId, node.connectionId])}
          target={node}
          onClose={close}
        />
      ),
    };
  }
  return { open: false, content: null };
}

function WorkspaceMainHeader({ chat }: { readonly chat: boolean }) {
  return (
    <ChatPageHeader divided={chat}>
      <div className="flex min-w-0 items-center gap-2 pr-3 mac-window:pr-0">
        <SidebarReveal />
        <MainTabs />
      </div>
      <ChatPageActions>{chat && <WorkspaceChatActions />}</ChatPageActions>
    </ChatPageHeader>
  );
}

function PageLayout({
  children,
  sidebar,
  panel,
}: {
  readonly children: ReactNode;
  readonly sidebar?: ReactNode;
  readonly panel: WorkspacePanel;
}) {
  const pwaNavigation = useGet(mobileChatViewport$);
  const homeDirectory = useGet(homeDirectory$);
  const workspacePanel = useImageDialogPanel(panel);
  const activeRoute = useGet(activeRoute$);

  const titlebar = useGet(macWorkspaceTitlebar$);
  const agentChatPage = activeRoute === "home";
  const mainTabs = useGet(canUseMainTabs$);
  const unified = useGet(workspaceModeEnabled$);

  const workspaceHeader = (
    <>
      <WorkspaceLoadNotice />
      {activeRoute !== "chat" &&
        activeRoute !== "home" &&
        activeRoute !== "project" && (
          <div
            className={cn(
              "shrink-0 [&>div]:mt-2",
              titlebar
                ? "pl-[max(0.75rem,var(--mac-workspace-start,0px))] pr-3 group-data-[chat-list=collapsed]/workspace-sheet:min-h-12"
                : "empty:hidden mac-window:pl-[var(--mac-workspace-start,0px)] [&>div]:mx-3",
            )}
          >
            <SidebarReveal />
          </div>
        )}
      <InstallBanner />
      <IosInstallModal />
      {pwaNavigation &&
        activeRoute !== "me" &&
        !(agentChatPage && homeDirectory) && <MobileTopBar />}
    </>
  );
  // Keep the transcript mounted when rotation crosses the mobile breakpoint.
  // Native scroll anchoring needs the same reading DOM on both sides.
  const workspaceContent = (
    <div
      className={cn(
        "flex min-h-0 flex-1 flex-col",
        pwaNavigation && "[--okou-safe-b:0px]",
      )}
    >
      {mainTabs && <WorkspaceMainHeader chat={activeRoute === "chat"} />}
      {children}
    </div>
  );
  const workspaceFooter = pwaNavigation ? <PwaBottomNavigation /> : null;
  return (
    <PageFrame
      sidebar={sidebar}
      panel={workspacePanel}
      header={workspaceHeader}
      directoryRoot={unified && agentChatPage && homeDirectory}
      footer={workspaceFooter}
      pwaNavigation={pwaNavigation}
    >
      {workspaceContent}
    </PageFrame>
  );
}

export function AppLayout({ children }: { children: ReactNode }) {
  const titlebar = useGet(macWorkspaceTitlebar$);
  const paletteColorTheme = useGet(paletteColorTheme$);
  const unified = useGet(workspaceModeEnabled$);
  const route = useGet(activeRoute$);
  const shellRef = useSet(threadPanelLayoutRootRef$);
  const pwaNavigation = useGet(mobileChatViewport$);

  return (
    <div
      ref={shellRef}
      data-slot="app-shell"
      className={cn(
        "box-border flex h-full max-h-full min-h-full w-full overflow-hidden bg-background pb-0",
        // Fill the root's padding box. Portals and fullscreen panels still
        // need the native safe area to keep their controls clear.
        titlebar && "absolute inset-0",
        // The workspace's ground is the whole rail, not a thin frame, so it
        // sits one stop below the sheet in either theme.
        "md:bg-workspace-ground",
      )}
      data-gradient-color-themes={
        paletteColorTheme === undefined ? undefined : true
      }
      data-color-theme={paletteColorTheme}
    >
      <ProjectDialogs />
      <ConnectorAccountDialogs />
      <ConnectorAccessManagementDialog />
      {unified && <RemoteSharingDialog />}
      {unified && <WorkspaceConnectorPickerDialog />}
      {unified && route !== "connectors" && <CustomConnectorDirectoryDialogs />}
      <SettingsDialogMount />
      <PersonalSubscriptionDialogs />
      <ChatShortcutHelpDialog />
      <ConcurrencyConfirmDialog />
      <CreditPurchaseConfirmDialog />
      <SubscriptionPurchaseConfirmDialog />
      <AttachmentLightboxMount />
      <MarkdownTableConnectionDialog />
      <DriveReviewDialog />
      <SkillImportDialogMount />

      <WorkflowWebhookUpgradeDialog />
      <QueuePlanUpgradeDialog />
      {/* Keep in-flight remote permission actions with the workspace owner. */}
      <ThreadComposerDialogsMount />
      {pwaNavigation ? (
        <>
          <ChatThreadDialogs />
          <ThreeColumnSearchDialogContainer />
        </>
      ) : (
        <Sidebar />
      )}
      {children}
    </div>
  );
}
