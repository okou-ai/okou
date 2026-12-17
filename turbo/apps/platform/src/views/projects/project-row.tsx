import { computersEnabled$ } from "../../signals/computers.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { projectDevice } from "./composer-project.tsx";
import {
  ProjectComputer,
  deviceLink,
} from "../okou-page/remote-device-directory.tsx";
import { ServiceChoices } from "../okou-page/remote-service-permissions.tsx";
import {
  projectIndicatorStates$,
  type ProjectIndicatorState,
} from "../../signals/projects/project-threads.ts";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  Archive,
  ArchiveRestore,
  ArrowUp,
  ArrowDown,
  ChevronDown,
  ChevronRight,
  Ellipsis,
  Folder,
  FolderOpen,
  FolderPlus,
  Pencil,
  Plus,
  SlidersHorizontal,
  Trash,
} from "lucide-react";
import {
  Button,
  buttonVariants,
  DropdownMenuSub,
  DropdownMenuSubTrigger,
  DropdownMenuSubContent,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  cn,
} from "@okouai/ui";
import type { Project } from "@okouai/api-contracts/validators/projects";
import {
  setProjectArchived$,
  unarchivedProjects$,
} from "../../signals/projects/projects.ts";
import {
  projectReorderEnabled$,
  stepProject$,
} from "../../signals/projects/project-order.ts";
import {
  openProjectEditor$,
  setProjectDialog$,
  projectDialog$,
} from "../../signals/projects/project-ui.ts";
import {
  setProjectExpandedWithMotion$,
  toggleProjectWithMotion$,
} from "../../signals/projects/project-fold.ts";
import { GLOBAL_KEYBOARD_SHORTCUTS } from "../../lib/global-keyboard-shortcuts.ts";
import { ChatThreadMenuShortcut } from "../okou-page/chat-thread-menu-shortcut.tsx";
import { HoverScrollTitle } from "../okou-page/hover-scroll-title.tsx";
import { useTitleReveal } from "../okou-page/use-title-reveal.ts";
import {
  projectRowKey,
  type ChatThreadListRow,
  type ProjectChatThreadListRow,
} from "../../signals/chat-page/chat-thread-list-rows.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { selectChatThreadFilter$ } from "../../signals/okou-page/chat-thread-filter-selection.ts";
import { selectedProjectId$ } from "../../signals/projects/project-navigation.ts";
import { Link } from "../router/link.tsx";
import { detach, Reason } from "../../signals/utils.ts";
import {
  useChatListFilterOptions,
  ChatThreadStateIndicator,
  ChatThreadStateText,
} from "../okou-page/sidebar-shared.tsx";

export type ProjectRowLayout = "sidebar" | "list";

interface ProjectRowProps {
  readonly project: Project;
  readonly touch: boolean;
  readonly layout: ProjectRowLayout;
}

function ProjectFoldMenuItem({
  project,
  expanded,
}: {
  project: Project;
  expanded: boolean;
}) {
  const { t } = useTranslation();
  const fold = useSet(setProjectExpandedWithMotion$);
  const signal = useGet(pageSignal$);
  const shortcut = expanded
    ? GLOBAL_KEYBOARD_SHORTCUTS.collapseProject
    : GLOBAL_KEYBOARD_SHORTCUTS.expandProject;
  const label = expanded
    ? t(($) => {
        return $.projects.collapse;
      })
    : t(($) => {
        return $.projects.expand;
      });
  const Icon = expanded ? Folder : FolderOpen;
  return (
    <DropdownMenuItem
      aria-label={label}
      aria-keyshortcuts={shortcut.ariaKeyShortcuts}
      onClick={() => {
        detach(fold(project.id, !expanded, signal), Reason.DomCallback);
      }}
    >
      <Icon size={16} />
      {label}
      <ChatThreadMenuShortcut shortcut={shortcut.binding} />
    </DropdownMenuItem>
  );
}

function ProjectMoveMenuItems({ project }: { project: Project }) {
  const { t } = useTranslation();
  const enabled = useGet(projectReorderEnabled$);
  const projects = useGet(unarchivedProjects$);
  const [moving, move] = useLoadableSet(stepProject$);
  const signal = useGet(pageSignal$);
  if (!enabled) {
    return null;
  }
  const index = projects.findIndex((item) => {
    return item.id === project.id;
  });
  return ([-1, 1] as const).map((direction) => {
    const shortcut =
      direction < 0
        ? GLOBAL_KEYBOARD_SHORTCUTS.moveChatPinUp
        : GLOBAL_KEYBOARD_SHORTCUTS.moveChatPinDown;
    const label =
      direction < 0
        ? t(($) => {
            return $.chat.sidebar.movePinUp;
          })
        : t(($) => {
            return $.chat.sidebar.movePinDown;
          });
    const Icon = direction < 0 ? ArrowUp : ArrowDown;
    return (
      <DropdownMenuItem
        key={direction}
        aria-label={label}
        aria-keyshortcuts={shortcut.ariaKeyShortcuts}
        aria-busy={moving.state === "loading"}
        disabled={
          moving.state === "loading" ||
          index === -1 ||
          projects[index + direction] === undefined
        }
        onClick={() => {
          detach(move(project.id, direction, signal), Reason.DomCallback);
        }}
      >
        <Icon size={16} />
        {label}
        <ChatThreadMenuShortcut shortcut={shortcut.binding} />
      </DropdownMenuItem>
    );
  });
}

interface ProjectMenuProps {
  project: Project;
  touch: boolean;
  indicator: ProjectIndicatorState | null;
  rowIndex: number;
}

type ProjectPopupProps = Pick<ProjectChatThreadListRow, "project" | "expanded">;

export function ProjectMenuPopup({
  row,
  nodeSidebar,
}: {
  row: ProjectChatThreadListRow;
  nodeSidebar: boolean;
}) {
  if (nodeSidebar && row.project.connectionId && row.project.path) {
    return <LocalProjectMenu project={row.project} expanded={row.expanded} />;
  }
  return <ProjectMenuContent project={row.project} expanded={row.expanded} />;
}

function LocalProjectMenu(props: ProjectPopupProps) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = projectDevice(devices, props.project.connectionId);
  return <ProjectMenuContent {...props} device={device} />;
}

function ProjectPermissionsItem({
  device,
}: {
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const label = (
    <>
      <SlidersHorizontal size={16} />
      {t(($) => {
        return $.remoteDevices.devicePermissions;
      })}
    </>
  );
  return (
    <>
      {device.services ? (
        <DropdownMenuSub>
          <DropdownMenuSubTrigger disabled={!device.services.length}>
            {label}
          </DropdownMenuSubTrigger>
          <DropdownMenuSubContent className="w-64">
            <ServiceChoices device={device} />
          </DropdownMenuSubContent>
        </DropdownMenuSub>
      ) : (
        <DropdownMenuItem
          render={
            <Link pathname="/connectors" options={deviceLink(device.id)} />
          }
        >
          {label}
        </DropdownMenuItem>
      )}
      <DropdownMenuSeparator />
    </>
  );
}

function ProjectMenuTrigger({
  project,
  touch,
  indicator,
  rowIndex,
}: ProjectMenuProps) {
  const { t } = useTranslation();
  return (
    <DropdownMenuTrigger
      payload={projectRowKey(project.id)}
      data-project-menu-id={project.id}
      render={
        <Button
          variant="quiet"
          size="icon-sm"
          iconSize="md"
          className={cn(
            "group/project-menu pointer-events-auto shrink-0",
            touch && "min-h-11 min-w-11",
          )}
          aria-label={t(
            ($) => {
              return $.projects.options;
            },
            {
              name: project.name,
            },
          )}
        />
      }
    >
      {indicator !== null ? (
        <>
          <span
            aria-hidden="true"
            data-testid="project-state-indicator"
            className="flex items-center justify-center md:group-hover/project:hidden group-focus-visible/project-menu:hidden md:group-data-[popup-open]/project-menu:hidden"
          >
            <ChatThreadStateIndicator state={indicator} rowIndex={rowIndex} />
          </span>
          <Ellipsis className="hidden md:group-hover/project:block group-focus-visible/project-menu:block md:group-data-[popup-open]/project-menu:block" />
        </>
      ) : (
        <Ellipsis />
      )}
    </DropdownMenuTrigger>
  );
}

function ProjectMenuContent({
  project,
  expanded,
  device,
}: ProjectPopupProps & { device?: RemoteDeviceDirectoryItem }) {
  const { t } = useTranslation();
  const editor = useSet(openProjectEditor$);
  const setArchived = useSet(setProjectArchived$);
  const { rename, toggleArchive } = GLOBAL_KEYBOARD_SHORTCUTS;
  const signal = useGet(pageSignal$);
  const open = useSet(setProjectDialog$);
  const dialog = useGet(projectDialog$);
  return (
    <DropdownMenuContent
      align="end"
      finalFocus={dialog ? false : undefined}
      data-project-menu-content-id={project.id}
    >
      <ProjectMoveMenuItems project={project} />
      <ProjectFoldMenuItem project={project} expanded={expanded} />
      {device && <ProjectPermissionsItem device={device} />}
      <DropdownMenuItem
        aria-keyshortcuts={rename.ariaKeyShortcuts}
        onClick={() => {
          return editor({ projectId: project.id }, project.name);
        }}
      >
        <Pencil size={16} />
        {t(($) => {
          return $.projects.rename;
        })}
        <ChatThreadMenuShortcut shortcut={rename.binding} />
      </DropdownMenuItem>
      <DropdownMenuItem
        aria-keyshortcuts={toggleArchive.ariaKeyShortcuts}
        onClick={() => {
          detach(
            setArchived(project.id, !project.archived, signal),
            Reason.DomCallback,
          );
        }}
      >
        {project.archived ? (
          <ArchiveRestore size={16} />
        ) : (
          <Archive size={16} />
        )}
        {project.archived
          ? t(($) => {
              return $.chat.sidebar.unarchive;
            })
          : t(($) => {
              return $.chat.sidebar.archive;
            })}
        <ChatThreadMenuShortcut shortcut={toggleArchive.binding} />
      </DropdownMenuItem>
      <DropdownMenuSeparator />
      <DropdownMenuItem
        className="text-destructive focus:text-destructive"
        onClick={() => {
          return open({ kind: "delete", projectId: project.id });
        }}
      >
        <Trash size={16} />
        {t(($) => {
          return $.projects.delete;
        })}
      </DropdownMenuItem>
    </DropdownMenuContent>
  );
}

function ProjectActions({
  project,
  touch,
  layout,
  indicator,
  rowIndex,
  active,
}: ProjectRowProps & {
  indicator: ProjectIndicatorState | null;
  rowIndex: number;
  active: boolean;
}) {
  const { t } = useTranslation();
  // The state glyph stands where the menu dots would, so it keeps the menu
  // visible at rest and only the other actions wait for hover or focus.
  const resting = indicator !== null;
  const label = t(
    ($) => {
      return $.projects.openHome;
    },
    { name: project.name },
  );
  return (
    <div
      className={cn(
        "group/project-actions pointer-events-none col-start-1 row-start-1 flex items-center justify-self-end group-hover/project:opacity-100 group-focus-within/project:opacity-100 has-[[data-popup-open]]:opacity-100",
        !resting && "md:[@media(hover:hover)_and_(pointer:fine)]:opacity-0",
        layout === "list" ? "gap-1" : "gap-0.5",
      )}
    >
      <Tooltip>
        <TooltipTrigger
          render={
            <Link
              pathname="/projects/:projectId"
              options={{ pathParams: { projectId: project.id } }}
              aria-label={label}
              aria-current={active ? "page" : undefined}
              className={cn(
                buttonVariants({
                  variant: "quiet",
                  size: "icon-sm",
                  iconSize: "md",
                }),
                "pointer-events-auto shrink-0",
                touch && "min-h-11 min-w-11",
                resting &&
                  "md:[@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/project:opacity-100 group-focus-within/project:opacity-100 group-has-[[data-popup-open]]/project:opacity-100",
              )}
            />
          }
        >
          <Plus />
        </TooltipTrigger>
        <TooltipContent>{label}</TooltipContent>
      </Tooltip>
      <ProjectMenuTrigger
        project={project}
        touch={touch}
        indicator={indicator}
        rowIndex={rowIndex}
      />
    </div>
  );
}

function ProjectTrigger({
  project,
  layout,
  touch,
  expanded,
  active,
  indicator,
}: {
  readonly project: Project;
  readonly layout: ProjectRowLayout;
  readonly touch: boolean;
  readonly expanded: boolean;
  readonly active: boolean;
  readonly indicator: ProjectIndicatorState | null;
}) {
  const { t } = useTranslation();
  const toggle = useSet(toggleProjectWithMotion$);
  const signal = useGet(pageSignal$);
  const titleReveal = useTitleReveal();
  const sidebar = useLastResolved(computersEnabled$);
  const FolderIcon = expanded ? FolderOpen : Folder;
  const Chevron = expanded ? ChevronDown : ChevronRight;
  const stateId = `project-state-${layout}-${project.id}`;
  const shortcut = expanded
    ? GLOBAL_KEYBOARD_SHORTCUTS.collapseProject
    : GLOBAL_KEYBOARD_SHORTCUTS.expandProject;
  return (
    <button
      {...titleReveal}
      type="button"
      data-project-trigger=""
      aria-expanded={expanded}
      aria-label={t(
        ($) => {
          return $.projects.toggle;
        },
        { name: project.name },
      )}
      aria-describedby={indicator !== null ? stateId : undefined}
      aria-keyshortcuts={shortcut.ariaKeyShortcuts}
      onClick={() => {
        detach(toggle(project.id, signal), Reason.DomCallback);
      }}
      className={cn(
        "group/project-fold col-start-1 row-start-1 flex min-w-0 items-center rounded-lg text-left text-sm text-nav-copy focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
        layout === "list" ? "h-14 gap-2 text-base leading-5" : "h-8",
        touch
          ? "pr-24"
          : "pr-18 md:[@media(hover:hover)_and_(pointer:fine)]:pr-8 group-hover/project:pr-18 group-focus-within/project:pr-18 group-has-[[data-popup-open]]/project:pr-18",
        active && "font-medium",
      )}
    >
      <span
        aria-hidden="true"
        className={cn(
          "flex shrink-0 items-center justify-center",
          layout === "list" ? "w-10 pl-3 pr-1" : "w-8 px-1",
        )}
      >
        <span className="md:group-hover/project:hidden group-focus-visible/project-fold:hidden">
          {sidebar && project.connectionId && project.path ? (
            <ProjectComputer
              connectionId={project.connectionId}
              title={project.path}
            />
          ) : (
            <FolderIcon size={16} className="opacity-70" />
          )}
        </span>
        <Chevron
          size={16}
          className="hidden opacity-70 md:group-hover/project:block group-focus-visible/project-fold:block"
        />
      </span>
      <HoverScrollTitle title={project.name} />
      {indicator !== null && (
        <span id={stateId}>
          <ChatThreadStateText state={indicator} />
        </span>
      )}
    </button>
  );
}

/** A Project's row folds its chats and links to its home. */
export function ProjectRow({
  row,
  rowIndex,
  touch,
  layout,
}: {
  readonly row: ProjectChatThreadListRow;
  /** The row's position in the whole chat list. */
  readonly rowIndex: number;
  readonly touch: boolean;
  readonly layout: ProjectRowLayout;
}) {
  const { project, expanded } = row;
  // A Project's page makes its row the list's current item.
  const active = useGet(selectedProjectId$) === project.id;
  const state =
    useLastResolved(projectIndicatorStates$)?.get(project.id) ?? null;
  // An unfolded Project leaves each state to the chat row that owns it.
  const indicator = expanded ? null : state;
  return (
    <div
      className={cn(
        "group/project grid min-w-0 grid-cols-[minmax(0,1fr)] items-center rounded-lg motion-safe:transition-colors motion-safe:duration-[180ms]",
        active ? "bg-state-selected" : "hover:bg-state-hover",
      )}
    >
      <ProjectTrigger
        project={project}
        layout={layout}
        touch={touch}
        expanded={expanded}
        active={active}
        indicator={indicator}
      />
      <ProjectActions
        project={project}
        touch={touch}
        layout={layout}
        indicator={indicator}
        rowIndex={rowIndex}
        active={active}
      />
    </div>
  );
}

/**
 * What an unfolded Project shows in place of its chats when the list has none:
 * the empty notice, then the way to its archived chats when it holds any.
 */
export function ProjectStatusRow({
  row,
  layout,
}: {
  readonly row: Extract<
    ChatThreadListRow,
    { readonly kind: "project-empty" | "project-archived" }
  >;
  readonly layout: ProjectRowLayout;
}) {
  const { t } = useTranslation();
  const { showAll } = useChatListFilterOptions();
  const selectFilter = useSet(selectChatThreadFilter$);
  const signal = useGet(pageSignal$);
  if (row.kind === "project-empty") {
    return (
      <p
        className={cn(
          "flex items-center text-xs text-nav-copy-muted",
          layout === "list" ? "h-14 px-3" : "h-8 px-2",
        )}
      >
        {t(($) => {
          return $.projects.empty;
        })}
      </p>
    );
  }
  return (
    <Button
      variant="ghost"
      size="sm"
      className={cn(
        "w-full justify-start font-normal text-nav-copy-muted",
        layout === "list" ? "h-14 px-3" : "h-8 px-2",
      )}
      onClick={() => {
        detach(selectFilter(showAll.filter, signal), Reason.DomCallback);
      }}
    >
      {showAll.label}
    </Button>
  );
}

export function ProjectCreateButton({ touch = false }: { touch?: boolean }) {
  const { t } = useTranslation();

  const open = useSet(openProjectEditor$);

  const label = t(($) => {
    return $.projects.create;
  });
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          render={
            <Button
              type="button"
              variant="quiet"
              size={touch ? "icon" : "icon-sm"}
              iconSize={touch ? "lg" : "md"}
              className={cn("shrink-0", touch && "min-h-11 min-w-11")}
              data-project-create=""
              aria-label={label}
              onClick={() => {
                return open();
              }}
            >
              <FolderPlus />
            </Button>
          }
        />
        <TooltipContent side="bottom">
          <p className="text-xs">{label}</p>
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}
