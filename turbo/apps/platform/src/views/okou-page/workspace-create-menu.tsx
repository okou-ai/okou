import {
  Button,
  buttonVariants,
  cn,
  Dialog,
  DialogTrigger,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  ShortcutTooltipGroup,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { ChevronDown, Edit, FolderPlus, Monitor, Plug } from "lucide-react";
import { useTranslation } from "react-i18next";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";
import {
  macWorkspaceTitlebar$,
  workspaceNewChatOptions$,
} from "../../signals/okou-page/nav.ts";
import { changeConnectorPickerOpen$ } from "../../signals/okou-page/workspace-connector-picker.ts";
import { openProjectEditor$ } from "../../signals/projects/project-ui.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { ChatThreadMenuShortcut } from "./chat-thread-menu-shortcut.tsx";
import { AddNodeDialogContent } from "./computer-use-download-dialog.tsx";

export function WorkspaceCreateMenu() {
  const { t } = useTranslation();
  const titlebar = useGet(macWorkspaceTitlebar$);
  const options = useGet(workspaceNewChatOptions$);
  const openProject = useSet(openProjectEditor$);
  const changePickerOpen = useSet(changeConnectorPickerOpen$);
  const { newChat, newProject } = useGet(shortcuts$);
  const chatLabel = t(($) => {
    return $.chat.newChat;
  });

  return (
    <div
      className={cn(
        "flex shrink-0 items-center rounded-lg border",
        titlebar ? "border-transparent" : "border-border bg-card",
      )}
    >
      <ShortcutTooltipGroup
        items={[
          {
            shortcut: newChat.binding,
            trigger: (
              <Link
                pathname={ROUTES.home}
                options={options}
                aria-label={chatLabel}
                aria-keyshortcuts={newChat.ariaKeyShortcuts}
                className={cn(
                  buttonVariants({
                    variant: "quiet",
                    size: "icon-sm",
                    iconSize: "md",
                  }),
                  "w-9",
                  !titlebar && "rounded-r-none text-foreground",
                )}
              >
                <Edit aria-hidden />
              </Link>
            ),
          },
        ]}
      />
      <span
        className={cn("h-4 border-l border-divider", titlebar && "invisible")}
      />
      <Dialog>
        <DropdownMenu>
          <DropdownMenuTrigger
            render={
              <Button
                variant="quiet"
                size="icon-sm"
                className={cn("w-6", !titlebar && "rounded-l-none")}
                highlightWhenOpen={titlebar}
                aria-label={t(($) => {
                  return $.appShell.sidebar.workspace.createMenu;
                })}
                showTooltip
                tooltipSide="bottom"
              />
            }
          >
            <ChevronDown aria-hidden />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" className="min-w-52">
            <DropdownMenuItem
              render={<Link pathname={ROUTES.home} options={options} />}
              aria-keyshortcuts={newChat.ariaKeyShortcuts}
            >
              <Edit aria-hidden />
              {chatLabel}
              <ChatThreadMenuShortcut shortcut={newChat.binding} />
            </DropdownMenuItem>
            <DropdownMenuItem
              aria-keyshortcuts={newProject.ariaKeyShortcuts}
              onClick={() => {
                openProject();
              }}
            >
              <FolderPlus aria-hidden />
              {t(($) => {
                return $.appShell.sidebar.workspace.newProject;
              })}
              <ChatThreadMenuShortcut shortcut={newProject.binding} />
            </DropdownMenuItem>
            <DropdownMenuSeparator />
            <DialogTrigger
              nativeButton={false}
              role="menuitem"
              render={<DropdownMenuItem />}
            >
              <Monitor aria-hidden />
              {t(($) => {
                return $.appShell.sidebar.workspace.newDevice;
              })}
            </DialogTrigger>
            <DropdownMenuItem
              aria-haspopup="dialog"
              onClick={() => {
                changePickerOpen(true);
              }}
            >
              <Plug aria-hidden />
              {t(($) => {
                return $.appShell.sidebar.workspace.newConnector;
              })}
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
        <AddNodeDialogContent />
      </Dialog>
    </div>
  );
}
