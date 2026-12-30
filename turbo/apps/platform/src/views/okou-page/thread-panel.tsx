import { WorkspacePanelClose } from "./workspace-panel-toggle.tsx";
import {
  useClosePanel,
  useTogglePanelFullscreen,
} from "./use-panel-actions.ts";
import { ThreadPanelHeader } from "./workspace-panel-header.tsx";
import {
  openToolArtifact$,
  toolAttachment$,
  type ToolPanel,
} from "../../signals/chat-page/tool-panel.ts";
import { ChatFeedbackSelection } from "./chat-feedback-selection.tsx";
import {
  browserPresence$,
  browserPanel$,
} from "../../signals/chat-page/browser-panel.ts";
import {
  type MailPanelTarget,
  closeMailPanel$,
  backLinkRef$,
  deleteMailDraft$,
} from "../../signals/chat-page/mail-panel.ts";
import { ProjectGitPanel } from "../projects/project-git.tsx";

import { ComputersPanel } from "./computers-panel.tsx";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import type { UIEvent as ReactUIEvent } from "react";
import { ExternalLink } from "lucide-react";
import { useGet, useLoadable, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  Panel,
  PanelBackLink,
  PanelBody,
  PanelHeader,
  PanelControls,
  FullscreenPanel,
  Skeleton,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";

import { numberFormat$ } from "../../signals/locale-formatters.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { openThreadArtifacts$ } from "../../signals/chat-page/panel-coordinator.ts";
import type { ThreadPanelTarget } from "../../signals/chat-page/thread-panel.ts";
import { artifactDetailPreview } from "../../signals/artifacts-page/artifact-catalog-preview.ts";
import {
  ArtifactCatalogEmpty,
  ArtifactCatalogError,
  ArtifactCatalogGrid,
  ArtifactCatalogSkeleton,
} from "../artifacts-page/artifact-catalog-grid.tsx";
import { BrowserSessionSidebar } from "./browser-session-sidebar.tsx";
import { BrowserPresence } from "./browser-presence.tsx";
import { MailDraftPanel } from "./mail-draft-panel.tsx";
import { MailDraftBatchPanel } from "./mail-draft-batch.tsx";
import { ThreadMailLink } from "./thread-mail.tsx";
import { artifactSidebarSyncTarget } from "./artifact-actions.tsx";
import {
  PendingArtifactPanel,
  ArtifactSidebar,
  ArtifactSidebarContent,
} from "./artifact-sidebar.tsx";
import { ArtifactDiagramLightbox } from "../components/artifact-diagram-lightbox.tsx";

// ---------------------------------------------------------------------------
// Thread-owned utility panel content.
//
// The outer PageLayout owns width, resize, and the responsive
// split. This module chooses among the mutually exclusive bodies and
// routes Close/Back/fullscreen into the owning thread's `sidebar` signals.
// ---------------------------------------------------------------------------

const ARTIFACT_AUTO_LOAD_THRESHOLD_PX = 800;

function useOpenThreadArtifacts(thread: ToolPanel): () => void {
  const open = useSet(openThreadArtifacts$);
  return () => {
    open(thread.threadId);
  };
}

function ThreadArtifactsPanel({ thread }: { readonly thread: ToolPanel }) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.artifacts.sidebar.panelTitle;
  });
  const sidebar = thread.panel;
  const catalogLoadable = useLastLoadable(sidebar.artifactCatalog.catalog$);
  const fullscreen = useGet(sidebar.fullscreen$);
  const toggleFullscreen = useTogglePanelFullscreen(sidebar.toggleFullscreen$);
  const close = useClosePanel(sidebar.close$);
  const openCatalogArtifact = useSet(openToolArtifact$);
  const [paging, loadMore] = useLoadableSet(sidebar.artifactCatalog.loadMore$);
  const viewSignal = useViewSignal();
  const numberFormat = useGet(numberFormat$);

  // useLastLoadable keeps the previously resolved pages rendered while the
  // session's background refresh replaces the first page, so reopening the
  // sidebar never falls back to the skeleton once data exists.
  const artifacts =
    catalogLoadable.state === "hasData" ? catalogLoadable.data.artifacts : null;
  const hasMore =
    catalogLoadable.state === "hasData" &&
    catalogLoadable.data.nextCursor !== null;

  const handleScroll = (event: ReactUIEvent<HTMLElement>) => {
    if (!hasMore || paging.state === "loading") {
      return;
    }
    const viewport = event.currentTarget;
    const distanceFromBottom =
      viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight;
    if (distanceFromBottom > ARTIFACT_AUTO_LOAD_THRESHOLD_PX) {
      return;
    }
    detach(
      loadMore(viewSignal),
      Reason.DomCallback,
      "thread artifacts sidebar paging",
    );
  };

  const artifactsContent =
    artifacts === null ? (
      catalogLoadable.state === "hasError" ? (
        <ArtifactCatalogError />
      ) : (
        <ArtifactCatalogSkeleton />
      )
    ) : artifacts.length === 0 ? (
      <ArtifactCatalogEmpty />
    ) : (
      <ArtifactCatalogGrid
        artifacts={artifacts}
        onOpen={(artifactId) => {
          openCatalogArtifact(artifactId);
        }}
      />
    );

  return (
    <FullscreenPanel
      as="aside"
      fullscreen={fullscreen}
      onExitFullscreen={toggleFullscreen}
      aria-label={title}
      data-testid="thread-sidebar-artifacts"
    >
      <ThreadPanelHeader
        title={title}
        fullscreen={fullscreen}
        onToggleFullscreen={toggleFullscreen}
        onClose={close}
        count={
          artifacts === null
            ? undefined
            : numberFormat.format(artifacts.length) + (hasMore ? "+" : "")
        }
      />
      <PanelBody onScroll={handleScroll} className="p-4 sm:p-6">
        {artifactsContent}
      </PanelBody>
    </FullscreenPanel>
  );
}

function ThreadArtifactUnavailable({ thread }: { readonly thread: ToolPanel }) {
  const { t } = useTranslation();
  const close = useClosePanel(thread.panel.close$);
  const backToArtifacts = useOpenThreadArtifacts(thread);
  return (
    <Panel
      aria-label={t(($) => {
        return $.artifacts.sidebar.singularTitle;
      })}
      data-testid="thread-sidebar-artifact-unavailable"
    >
      <ThreadPanelHeader
        title={t(($) => {
          return $.artifacts.sidebar.singularTitle;
        })}
        onBack={backToArtifacts}
        onClose={close}
      />
      <PanelBody
        scrollable={false}
        className="flex items-center justify-center px-6 text-center text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.artifacts.sidebar.unavailable;
        })}
      </PanelBody>
    </Panel>
  );
}

function ThreadSharedArtifactDetail({
  title,
  sharedThreadId,
  onBack,
  onClose,
}: {
  readonly title: string;
  readonly sharedThreadId: string;
  readonly onBack: () => void;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Panel>
      <ThreadPanelHeader title={title} onBack={onBack} onClose={onClose} />
      <PanelBody
        scrollable={false}
        className="flex items-center justify-center p-6"
      >
        <a
          href={`/share/threads/${encodeURIComponent(sharedThreadId)}`}
          target="_blank"
          rel="noreferrer"
          className="inline-flex h-9 items-center gap-2 rounded-md bg-primary px-4 text-sm font-medium text-primary-foreground hover:bg-primary-hover"
        >
          <ExternalLink size={16} />
          {t(($) => {
            return $.artifacts.actions.openNewWindow;
          })}
        </a>
      </PanelBody>
    </Panel>
  );
}

function ThreadArtifactDetail({ thread }: { readonly thread: ToolPanel }) {
  const sidebar = thread.panel;
  const fullscreen = useGet(sidebar.fullscreen$);
  const toggleFullscreen = useTogglePanelFullscreen(sidebar.toggleFullscreen$);
  const close = useClosePanel(sidebar.close$);
  const setArtifactSourceRef = useSet(thread.feedback.setArtifactSourceRef$);
  const backToArtifacts = useOpenThreadArtifacts(thread);
  const detailLoadable = useLastLoadable(
    sidebar.artifactCatalog.selectedArtifactDetail$,
  );

  const fullscreenState = {
    active: fullscreen,
    toggle: toggleFullscreen,
  };
  if (detailLoadable.state === "loading") {
    return (
      <PendingArtifactPanel
        onBack={backToArtifacts}
        onClose={close}
        fullscreenState={fullscreenState}
      >
        <PanelBody scrollable={false} className="px-4 py-4">
          <Skeleton className="h-full w-full" />
        </PanelBody>
      </PendingArtifactPanel>
    );
  }

  const detail =
    detailLoadable.state === "hasData" ? detailLoadable.data : null;
  if (!detail) {
    // 404 (or a load error) keeps the panel mounted so the page layout does
    // not jump; the list stays one Back away.
    return <ThreadArtifactUnavailable thread={thread} />;
  }

  if (detail.kind === "shared-thread") {
    return (
      <ThreadSharedArtifactDetail
        title={detail.title}
        sharedThreadId={detail.sharedThread.id}
        onBack={backToArtifacts}
        onClose={close}
      />
    );
  }

  const preview = artifactDetailPreview(detail);
  return (
    <>
      <ArtifactSidebarContent
        catalogDetail={detail}
        readOwner$={sidebar.readArtifactOwner$}
        syncTarget={artifactSidebarSyncTarget({
          threadId: thread.threadId,
          file: {
            artifactId: detail.id,
            filename: preview.filename,
            googleDriveConnectionId: detail.googleDriveConnectionId,
            googleDriveSync: detail.googleDriveSync,
          },
        })}
        artifactRef={{
          url: preview.url,
          resourceUrl$: sidebar.selectedArtifactResourceUrl$,
          imageUrl$: sidebar.selectedArtifactImageUrl$,
          shareUrl$: sidebar.selectedArtifactShareUrl$,
          kind: preview.kind,
          filename: preview.filename,
          contentType: preview.contentType,
        }}
        artifactKind={
          detail.kind === "presentation"
            ? "presentation-html"
            : detail.kind === "hosted-site"
              ? "hosted-site"
              : undefined
        }
        imageCanvasSignals={sidebar.imageCanvas}
        text$={sidebar.selectedArtifactText$}
        markdownTree$={sidebar.selectedArtifactMarkdownTree$}
        markdownSelection={
          detail.kind === "file" && thread.threadId
            ? {
                threadId: thread.threadId,
                source: {
                  type: "artifact",
                  fileId: detail.file.id,
                  filenameSnapshot: detail.file.filename,
                  artifactId: detail.id,
                },
                ref: setArtifactSourceRef,
              }
            : undefined
        }
        fullscreenState={fullscreenState}
        onBack={backToArtifacts}
        onClose={close}
      />
      <ArtifactDiagramLightbox signals={sidebar.diagram} />
    </>
  );
}

export function MailPanel({ target }: { target: MailPanelTarget }) {
  const close = useSet(closeMailPanel$);
  const session = useGet(authenticatedSessionKey$);
  if (target.type === "batch-preview") {
    return <BatchPreview target={target} onClose={close} />;
  }
  return target.type === "email-batch" ? (
    <MailDraftBatchPanel
      key={target.signals.batchId}
      signals={target.signals}
      onClose={close}
    />
  ) : (
    <ThreadMailDraftPanel
      key={JSON.stringify([
        session,
        target.threadId,
        target.signals.mailDraftId,
      ])}
      target={target}
    />
  );
}

function BatchPreview({
  target,
  onClose,
}: {
  target: Extract<MailPanelTarget, { type: "batch-preview" }>;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const batch = useLoadable(target.signals.storedBatch$);
  const unavailable =
    batch.state === "hasError" || (batch.state === "hasData" && !batch.data);
  return (
    <Panel aria-busy={!unavailable}>
      <ThreadPanelHeader
        title={t(($) => {
          return $.chat.mail.batch.review;
        })}
        onClose={onClose}
      />
      <PanelBody>
        {unavailable &&
          t(($) => {
            return $.chat.mail.unavailable;
          })}
      </PanelBody>
    </Panel>
  );
}

function ThreadMailDraftPanel({
  target,
}: {
  target: Extract<MailPanelTarget, { type: "email-draft" }>;
}) {
  const { signals, fromMailList, fromMailBatchId } = target;
  const close = useSet(closeMailPanel$);
  const backLinkRef = useSet(backLinkRef$);
  const { t } = useTranslation();
  if (!fromMailList && !fromMailBatchId) {
    return (
      <MailDraftPanel
        signals={signals}
        onClose={close}
        deleteDraft$={deleteMailDraft$}
      />
    );
  }
  return (
    <Panel render={<div />}>
      <PanelHeader>
        <PanelBackLink
          className="mr-auto"
          ref={backLinkRef}
          render={
            <ThreadMailLink
              thread={target}
              destination={
                fromMailBatchId
                  ? { view: "batch", batchId: fromMailBatchId }
                  : { view: "list" }
              }
            />
          }
        >
          {t(($) => {
            return $.chat.mail.manager.back;
          })}
        </PanelBackLink>
        <PanelControls
          close={
            <WorkspacePanelClose
              onClick={close}
              aria-label={t(($) => {
                return $.chat.mail.closeDetails;
              })}
            />
          }
        />
      </PanelHeader>
      <PanelBody scrollable={false}>
        <MailDraftPanel
          signals={signals}
          onClose={close}
          deleteDraft$={deleteMailDraft$}
          showCloseButton={false}
        />
      </PanelBody>
    </Panel>
  );
}

function ThreadBrowserSessionPanel({ thread }: { readonly thread: ToolPanel }) {
  const fullscreen = useGet(thread.panel.fullscreen$);
  const toggleFullscreen = useTogglePanelFullscreen(
    thread.panel.toggleFullscreen$,
  );
  const presence = useGet(browserPresence$);
  const viewer = useGet(browserPanel$);
  if (!viewer || !presence || viewer.threadId !== thread.threadId) {
    return null;
  }
  return (
    <BrowserSessionSidebar
      fullscreen={fullscreen}
      onToggleFullscreen={toggleFullscreen}
      signals={viewer}
      closeSidebar$={thread.panel.close$}
      overlay={<BrowserPresence presence={presence} />}
    />
  );
}

export function GitPanel({
  projectId,
  onClose,
}: {
  projectId: string;
  onClose: () => void;
}) {
  return (
    <Panel>
      <ProjectGitPanel
        projectId={projectId}
        header={(title) => {
          return <ThreadPanelHeader title={title} onClose={onClose} />;
        }}
      />
    </Panel>
  );
}

function ThreadComputers({ thread }: { readonly thread: ToolPanel }) {
  const { t } = useTranslation();
  const close = useClosePanel(thread.panel.close$);
  const session = useGet(authenticatedSessionKey$);
  const title = t(($) => {
    return $.remoteDevices.title;
  });
  return (
    <Panel aria-label={title}>
      <ThreadPanelHeader title={title} onClose={close} />
      <ComputersPanel key={session} thread={thread} />
    </Panel>
  );
}

function AttachmentPanel({ thread }: { thread: ToolPanel }) {
  const attachment = useLoadable(toolAttachment$);
  const active = useGet(thread.panel.fullscreen$);
  const toggle = useTogglePanelFullscreen(thread.panel.toggleFullscreen$);
  const close = useClosePanel(thread.panel.close$);
  if (
    attachment.state === "hasError" ||
    (attachment.state === "hasData" && attachment.data === null)
  ) {
    return <ThreadArtifactUnavailable thread={thread} />;
  }
  if (attachment.state !== "hasData" || !attachment.data) {
    return (
      <PendingArtifactPanel
        fullscreenState={{ active, toggle }}
        attachmentId={thread.panel.attachment?.id}
        onClose={close}
      >
        <PanelBody scrollable={false} className="p-4">
          <Skeleton className="h-full w-full" />
        </PanelBody>
      </PendingArtifactPanel>
    );
  }
  return (
    <ArtifactSidebar
      artifactRef={attachment.data}
      readOwner$={thread.panel.readArtifactOwner$}
      thread={thread}
      fullscreenState={{ active, toggle }}
      onClose={close}
    />
  );
}
export function ThreadPanelSlot({
  thread,
  target,
}: {
  readonly thread: ToolPanel;
  readonly target: ThreadPanelTarget;
}) {
  switch (target.type) {
    case "artifacts": {
      return <ThreadArtifactsPanel thread={thread} />;
    }
    case "artifact": {
      return (
        <>
          {target.source === "attachment" ? (
            <AttachmentPanel thread={thread} />
          ) : (
            <ThreadArtifactDetail key={thread.threadId} thread={thread} />
          )}
          <ChatFeedbackSelection feedback={thread.feedback} />
        </>
      );
    }
    case "remote-access": {
      return <ThreadComputers key={thread.threadId} thread={thread} />;
    }
    case "automations": {
      // Rendered by Workspace: the automations body lives in
      // the page module and importing it here would create an import cycle.
      return null;
    }
    case "browser": {
      return <ThreadBrowserSessionPanel thread={thread} />;
    }
  }
}
