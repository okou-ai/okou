import { useGet, useSet } from "ccstate-react";
import {
  GitBranch,
  Globe,
  Monitor,
  Package,
  type LucideIcon,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  getShortcutParts,
  Kbd,
  Panel,
  PanelBody,
  PanelControls,
  PanelHeader,
} from "@okouai/ui";
import {
  openProjectGit$,
  openThreadArtifacts$,
  openThreadBrowserSession$,
  openThreadComputers$,
} from "../../signals/chat-page/panel-coordinator.ts";
import { currentChatThreadId$ } from "../../signals/chat-thread-list.ts";
import { workspaceSidebar$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { currentLocalProjectId$ } from "../../signals/projects/project-git-workspace.ts";
import { WorkspacePanelClose } from "./workspace-panel-toggle.tsx";

const MODIFIER_SLOT = "\u{E000}";

function GuideAction({
  icon: Icon,
  label,
  onClick,
}: {
  readonly icon: LucideIcon;
  readonly label: string;
  readonly onClick: () => void;
}) {
  return (
    <Button
      variant="quiet"
      iconSize="lg"
      className="h-auto min-w-0 max-w-32 flex-1 flex-col justify-start gap-2 rounded-xl px-2 py-3 text-[13px] font-normal whitespace-normal text-foreground"
      onClick={onClick}
    >
      <span className="grid size-11 place-items-center rounded-2xl bg-secondary">
        <Icon />
      </span>
      {label}
    </Button>
  );
}

function GuideActions() {
  const { t } = useTranslation();
  const unified = useGet(workspaceSidebar$);
  const threadId = useGet(currentChatThreadId$);
  const projectId = useGet(currentLocalProjectId$);
  const openArtifacts = useSet(openThreadArtifacts$);
  const openBrowser = useSet(openThreadBrowserSession$);
  const openGit = useSet(openProjectGit$);
  const openDevices = useSet(openThreadComputers$);
  return (
    <div className="mt-4 flex w-full max-w-sm justify-center gap-1 empty:hidden">
      {(threadId || !unified) && (
        <GuideAction
          icon={Package}
          label={
            threadId
              ? t(($) => {
                  return $.artifacts.sidebar.panelTitle;
                })
              : t(($) => {
                  return $.appShell.panelStart.allArtifacts;
                })
          }
          onClick={() => {
            openArtifacts(threadId);
          }}
        />
      )}
      {threadId && (
        <GuideAction
          icon={Globe}
          label={t(($) => {
            return $.browserSession.title;
          })}
          onClick={() => {
            openBrowser(threadId);
          }}
        />
      )}
      {projectId && (
        <GuideAction
          icon={GitBranch}
          label={t(($) => {
            return $.appShell.panelStart.gitChanges;
          })}
          onClick={() => {
            openGit(projectId);
          }}
        />
      )}
      {!unified && (
        <GuideAction
          icon={Monitor}
          label={t(($) => {
            return $.remoteDevices.title;
          })}
          onClick={() => {
            openDevices(threadId);
          }}
        />
      )}
    </div>
  );
}

export function WorkspacePanelStart({
  onClose,
}: {
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.appShell.panelStart.title;
  });
  const [beforeKey, afterKey] = t(
    ($) => {
      return $.appShell.panelStart.openChat;
    },
    { modifier: MODIFIER_SLOT },
  ).split(MODIFIER_SLOT);
  return (
    <Panel aria-label={title}>
      <PanelHeader className="justify-end border-transparent">
        <PanelControls
          close={
            <WorkspacePanelClose
              onClick={onClose}
              aria-label={t(($) => {
                return $.actions.close;
              })}
            />
          }
        />
      </PanelHeader>
      <PanelBody contentClassName="flex flex-col items-center justify-center px-5 pt-6 pb-20 text-center">
        <h2 className="text-base font-medium">{title}</h2>
        <GuideActions />
        <p className="mt-4 max-w-sm text-sm text-muted-foreground">
          {beforeKey}
          <Kbd className="align-bottom">{getShortcutParts("alt")}</Kbd>
          {afterKey}
        </p>
      </PanelBody>
    </Panel>
  );
}
