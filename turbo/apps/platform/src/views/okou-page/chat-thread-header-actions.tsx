import { pageSignal$ } from "../../signals/page-signal.ts";
import { panelCollapsed$ } from "../../signals/chat-page/panel-location.ts";
import { useClosePanel } from "./use-panel-actions.ts";
import { gitProjectId$ } from "../../signals/projects/project-git.ts";
import { threadProjects$ } from "../../signals/projects/project-git-workspace.ts";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  Archive,
  ArchiveRestore,
  Bell,
  BellOff,
  Clock,
  Ellipsis,
  GitBranch,
  Globe,
  Mail,
  Monitor,
  Pencil,
  Pin,
  PinOff,
} from "lucide-react";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
} from "@okouai/ui";
import type { ChatPanelSignals } from "../../signals/chat-page/chat-panel-signals.ts";
import { openRenameChatThreadDialogForThreadId$ } from "../../signals/chat-page/chat-thread-rename.ts";
import {
  openThreadComputers$,
  closeWorkspacePanel$,
  threadToolLocation$,
  openProjectGit$,
  openThreadAutomations$,
  openThreadBrowserSession$,
  openThreadMailList$,
} from "../../signals/chat-page/panel-coordinator.ts";
import { useChatHeaderTransitioning } from "./chat-header-actions.ts";
import { ChatHeaderIconButton } from "./chat-header-icon-button.tsx";
import { setChatThreadArchivedWithFeedback$ } from "../../signals/chat-page/chat-thread-archive.ts";
import { setChatThreadMutedWithFeedback$ } from "../../signals/chat-page/chat-thread-mute.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";

import { rootSignal$ } from "../../signals/root-signal.ts";

// Keep muted status visible without opening the menu.
export function ChatThreadMutedButton({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const rootSignal = useGet(rootSignal$);
  const muted = useGet(thread.threadMeta$)?.muted === true;
  const setMuted = useSet(setChatThreadMutedWithFeedback$);
  if (!muted) {
    return null;
  }

  return (
    <ChatHeaderIconButton
      thread={thread}
      icon={<BellOff />}
      label={t(($) => {
        return $.chat.sidebar.unmute;
      })}
      usage={{
        kind: "action",
        onClick: () => {
          detach(
            setMuted({ threadId: thread.threadId, muted: false }, rootSignal),
            Reason.DomCallback,
          );
        },
      }}
    />
  );
}

function MobileMuteMenuItem({ thread }: { readonly thread: ChatPanelSignals }) {
  const { t } = useTranslation();
  const rootSignal = useGet(rootSignal$);
  const muted = useGet(thread.threadMeta$)?.muted === true;
  const setMuted = useSet(setChatThreadMutedWithFeedback$);
  return (
    <DropdownMenuItem
      className="min-h-11"
      onClick={() => {
        detach(
          setMuted({ threadId: thread.threadId, muted: !muted }, rootSignal),
          Reason.DomCallback,
        );
      }}
    >
      {muted ? <Bell size={16} /> : <BellOff size={16} />}
      {muted
        ? t(($) => {
            return $.chat.sidebar.unmute;
          })
        : t(($) => {
            return $.chat.sidebar.mute;
          })}
    </DropdownMenuItem>
  );
}

function MobileBrowserMenuItem({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const openBrowser = useSet(openThreadBrowserSession$);
  const transitioning = useChatHeaderTransitioning(thread);
  return (
    <DropdownMenuItem
      className="min-h-11"
      disabled={transitioning}
      onClick={() => {
        openBrowser(thread.threadId);
      }}
    >
      <Globe size={16} />
      {t(($) => {
        return $.chat.thread.openBrowser;
      })}
    </DropdownMenuItem>
  );
}

export function ProjectGitAction({
  thread,
  mobile = false,
}: {
  readonly thread: ChatPanelSignals;
  readonly mobile?: boolean;
}) {
  const { t } = useTranslation();
  const project = useGet(threadProjects$).get(thread.threadId);
  const git = useGet(gitProjectId$);
  const collapsed = useGet(panelCollapsed$);
  const open = useSet(openProjectGit$);
  const close = useClosePanel(closeWorkspacePanel$);
  if (!project) {
    return null;
  }
  const label = t(
    ($) => {
      return $.projectGit.title;
    },
    { name: project.name },
  );
  const pressed = !collapsed && git === project.id;
  function select() {
    if (pressed && !mobile) {
      close();
    } else if (project) {
      open(project.id);
    }
  }
  return mobile ? (
    <DropdownMenuItem className="min-h-11" onClick={select}>
      <GitBranch size={16} />
      {label}
    </DropdownMenuItem>
  ) : (
    <ChatHeaderIconButton
      thread={thread}
      icon={<GitBranch />}
      label={label}
      usage={{ kind: "sidebar", pressed, onClick: select }}
    />
  );
}

export function ChatComputersAction({
  thread,
  mobile = false,
}: {
  readonly thread: ChatPanelSignals;
  readonly mobile?: boolean;
}) {
  const { t } = useTranslation();
  const open = useSet(openThreadComputers$);
  const close = useClosePanel(closeWorkspacePanel$);
  const tool = useGet(threadToolLocation$);
  const collapsed = useGet(panelCollapsed$);
  const target = !collapsed && tool.threadId === thread.threadId ? tool : null;
  const transitioning = useChatHeaderTransitioning(thread);

  const label = t(($) => {
    return $.remoteDevices.title;
  });
  const pressed = target?.type === "computers";
  function select() {
    if (pressed && !mobile) {
      close();
    } else {
      open(thread.threadId);
    }
  }
  return mobile ? (
    <DropdownMenuItem
      className="min-h-11"
      disabled={transitioning}
      onClick={select}
    >
      <Monitor size={16} />
      {label}
    </DropdownMenuItem>
  ) : (
    <ChatHeaderIconButton
      thread={thread}
      icon={<Monitor />}
      label={label}
      usage={{ kind: "sidebar", pressed, onClick: select }}
    />
  );
}

export function MobileChatThreadMoreMenu({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const pinned = useGet(thread.pin.pinned$);
  const [pinLoadable, setPinned] = useLoadableSet(thread.pin.setPinned$);
  const openRename = useSet(openRenameChatThreadDialogForThreadId$);
  const archived = useGet(thread.threadMeta$)?.archived === true;
  const [archiveLoadable, archive] = useLoadableSet(
    setChatThreadArchivedWithFeedback$,
  );
  const archiving = archiveLoadable.state === "loading";
  const openAutomations = useSet(openThreadAutomations$);
  const transitioning = useChatHeaderTransitioning(thread);

  return (
    <DropdownMenu>
      <ChatHeaderIconButton
        thread={thread}
        icon={<Ellipsis />}
        label={t(($) => {
          return $.chat.actions.more;
        })}
        largeTarget
        usage={{ kind: "popup", popup: "menu" }}
      />
      <DropdownMenuContent align="end" className="min-w-48">
        <DropdownMenuItem
          className="min-h-11"
          disabled={pinLoadable.state === "loading"}
          onClick={() => {
            detach(setPinned(!pinned, viewSignal), Reason.DomCallback);
          }}
        >
          {pinned ? <PinOff size={16} /> : <Pin size={16} />}
          {pinned
            ? t(($) => {
                return $.chat.sidebar.unpin;
              })
            : t(($) => {
                return $.chat.sidebar.pin;
              })}
        </DropdownMenuItem>
        <DropdownMenuItem
          className="min-h-11"
          onClick={() => {
            detach(openRename(thread.threadId, viewSignal), Reason.DomCallback);
          }}
        >
          <Pencil size={16} />
          {t(($) => {
            return $.chat.actions.rename;
          })}
        </DropdownMenuItem>
        <MobileMuteMenuItem thread={thread} />
        <DropdownMenuItem
          className="min-h-11"
          disabled={archiving}
          onClick={() => {
            detach(
              archive(
                {
                  threadId: thread.threadId,
                  archived: !archived,
                  leaveThread: true,
                },
                // Archiving navigates away immediately, which aborts the page signal.
                rootSignal,
              ),
              Reason.DomCallback,
            );
          }}
        >
          {archived ? <ArchiveRestore size={16} /> : <Archive size={16} />}
          {archived
            ? t(($) => {
                return $.chat.sidebar.unarchive;
              })
            : t(($) => {
                return $.chat.sidebar.archive;
              })}
        </DropdownMenuItem>
        <DropdownMenuSeparator />
        <DropdownMenuItem
          className="min-h-11"
          disabled={transitioning}
          onClick={() => {
            openAutomations(thread.threadId);
          }}
        >
          <Clock size={16} />
          {t(($) => {
            return $.chat.automations.title;
          })}
        </DropdownMenuItem>
        <MobileBrowserMenuItem thread={thread} />
        <ProjectGitAction thread={thread} mobile />
        <ChatComputersAction thread={thread} mobile />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

export function DesktopChatThreadMoreMenu({
  thread,
}: {
  readonly thread: ChatPanelSignals;
}) {
  const { t } = useTranslation();
  const transitioning = useChatHeaderTransitioning(thread);
  const openAutomations = useSet(openThreadAutomations$);
  const openBrowser = useSet(openThreadBrowserSession$);
  const openMail = useSet(openThreadMailList$);
  const page = useGet(pageSignal$);

  const tool = useGet(threadToolLocation$);
  const collapsed = useGet(panelCollapsed$);
  const target = !collapsed && tool.threadId === thread.threadId ? tool : null;
  return (
    <>
      <DropdownMenu>
        <ChatHeaderIconButton
          id={`mail-trigger-${thread.threadId}`}
          thread={thread}
          icon={<Ellipsis />}
          label={t(($) => {
            return $.chat.actions.more;
          })}
          usage={{ kind: "popup", popup: "menu" }}
        />
        <DropdownMenuContent align="end" className="min-w-48">
          <DropdownMenuRadioGroup
            value={
              target?.type === "automations" || target?.type === "browser"
                ? target.type
                : null
            }
          >
            <DropdownMenuRadioItem
              value="automations"
              closeOnClick
              disabled={transitioning}
              onClick={() => {
                openAutomations(thread.threadId);
              }}
            >
              <Clock size={16} />
              {t(($) => {
                return $.chat.automations.title;
              })}
              <DropdownMenuRadioItemIndicator />
            </DropdownMenuRadioItem>
            <DropdownMenuItem
              disabled={transitioning}
              onClick={() => {
                openMail(thread.threadId, page);
              }}
            >
              <Mail size={16} />
              {t(($) => {
                return $.chat.mail.manager.open;
              })}
            </DropdownMenuItem>
            <DropdownMenuRadioItem
              value="browser"
              closeOnClick
              disabled={transitioning}
              onClick={() => {
                return openBrowser(thread.threadId);
              }}
            >
              <Globe size={16} />
              {t(($) => {
                return $.chat.thread.openBrowser;
              })}
              <DropdownMenuRadioItemIndicator />
            </DropdownMenuRadioItem>
          </DropdownMenuRadioGroup>
        </DropdownMenuContent>
      </DropdownMenu>
    </>
  );
}
