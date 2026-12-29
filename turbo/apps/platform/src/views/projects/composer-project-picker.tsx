import { ProjectComputer } from "../okou-page/remote-device-directory.tsx";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { FolderDeviceMenu } from "./folder-device-menu.tsx";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { folderBasename, projectDevice } from "./composer-project.tsx";
import {
  Button,
  DropdownChevron,
  type ButtonProps,
  Input,
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
  cn,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  Check,
  CircleDashed,
  Folder,
  FolderPlus,
  Laptop,
  Search,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { ComposerProjectSignals } from "../../signals/projects/composer-project.ts";
import {
  formatDisplayPath,
  projectHomes$,
} from "../../signals/projects/project-path.ts";
import { openProjectEditor$ } from "../../signals/projects/project-ui.ts";
import { projects$ } from "../../signals/projects/projects.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

// Both labels share one line when the preferred text fits. It takes all
// spare space, leaving the fallback zero width. Otherwise it wraps out of
// view and the fallback has the whole line. No viewport breakpoints.
function FittingLabel({
  preferred,
  children,
}: {
  preferred: string;
  children: React.ReactNode;
}) {
  return (
    <span className="flex h-lh min-w-0 flex-wrap text-left overflow-hidden whitespace-nowrap">
      <span className="w-0 flex-1 truncate">{children}</span>
      <span className="w-max min-w-full shrink-0">{preferred}</span>
    </span>
  );
}

function ProjectLocation({
  path,
  device,
}: {
  path: string;
  device: string | undefined;
}) {
  const folder = folderBasename(path) || "/";
  const location = device ? `${device} · ${path}` : path;
  return (
    <span
      className="flex min-w-0 items-center gap-1 text-muted-foreground"
      title={location}
    >
      <Laptop size={14} className="shrink-0" aria-hidden />
      <span className="sr-only">{location}</span>
      <span className="min-w-0" aria-hidden>
        <FittingLabel preferred={location}>
          {device ? (
            <FittingLabel preferred={`${device} · ${folder}`}>
              {folder}
            </FittingLabel>
          ) : (
            folder
          )}
        </FittingLabel>
      </span>
    </span>
  );
}

function BoundLocation({
  projectId,
  connectionId,
  path,
  signals,
}: {
  signals: ComposerSignals;
  projectId: string;
  connectionId: string;
  path: string;
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const homes = useLastResolved(projectHomes$);
  const device = projectDevice(devices, connectionId);
  const displayPath = formatDisplayPath(path, homes?.[connectionId]);
  const label = device ? `${device.displayName} · ${displayPath}` : displayPath;
  return (
    <span className="flex shrink-0">
      {device ? (
        <FolderDeviceMenu
          signals={signals.folderAccess}
          threadId={signals.threadId}
          connectionId={connectionId}
          device={device}
          path={displayPath}
          projectId={projectId}
        >
          <ProjectComputer connectionId={connectionId} title={label} />
          <span className="sr-only">{label}</span>
        </FolderDeviceMenu>
      ) : (
        <ProjectComputer connectionId={connectionId} title={label} />
      )}
    </span>
  );
}

function ProjectName({ project }: { project: Project }) {
  return (
    <span className="sr-only composer-wide:not-sr-only composer-wide:truncate">
      {project.name}
    </span>
  );
}

function ProjectOptions({ picker }: { picker: ComposerProjectSignals }) {
  const { t } = useTranslation();
  const projects = useGet(projects$);
  const homes = useLastResolved(projectHomes$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const search = useGet(picker.search$);
  const setSearch = useSet(picker.setSearch$);
  const select = useSet(picker.select$);
  const signal = useViewSignal();
  const openEditor = useSet(openProjectEditor$);
  const placeholder = t(($) => {
    return $.projects.searchLocation;
  });
  const query = search.trim().toLocaleLowerCase();
  const matches = projects.flatMap((project) => {
    const device = projectDevice(devices, project.connectionId)?.displayName;
    const displayPath =
      project.connectionId && project.path
        ? formatDisplayPath(project.path, homes?.[project.connectionId])
        : null;
    return [project.name, device, project.path, displayPath].some((value) => {
      return value?.toLocaleLowerCase().includes(query);
    })
      ? [{ project, device, displayPath }]
      : [];
  });
  return (
    <div className="flex min-h-0 flex-col">
      <div className="shrink-0 border-b border-divider px-2.5 py-2">
        <div className="relative">
          <Search
            size={16}
            aria-hidden
            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
          />
          <Input
            type="search"
            value={search}
            aria-label={placeholder}
            placeholder={placeholder}
            className="pl-8"
            onChange={(event) => {
              setSearch(event.currentTarget.value);
            }}
          />
        </div>
      </div>
      <div className="min-h-0 flex-1 overflow-y-auto p-1">
        {!query && (
          <PopoverClose
            render={
              <PopoverItem
                onClick={() => {
                  detach(select(null, signal), Reason.DomCallback);
                }}
              />
            }
          >
            <CircleDashed aria-hidden />
            {t(($) => {
              return $.projects.noProject;
            })}
            {!picker.projectId && <Check className="ml-auto" aria-hidden />}
          </PopoverClose>
        )}
        {matches.map(({ project, device, displayPath }) => {
          const current = picker.projectId === project.id;
          return (
            <PopoverClose
              key={project.id}
              render={
                <PopoverItem
                  aria-current={current}
                  className="aria-[current=true]:bg-state-hover"
                  onClick={() => {
                    detach(select(project.id, signal), Reason.DomCallback);
                  }}
                />
              }
            >
              <Folder size={16} className="shrink-0" aria-hidden />
              <span className="flex min-w-0 flex-1 flex-col gap-0.5">
                <span className="truncate">{project.name}</span>
                {displayPath && (
                  <span className="text-xs">
                    <ProjectLocation path={displayPath} device={device} />
                  </span>
                )}
              </span>
              {current && <Check aria-hidden />}
            </PopoverClose>
          );
        })}
        {query && matches.length === 0 && (
          <p className="p-3 text-sm text-muted-foreground">
            {t(($) => {
              return $.projects.noMatches;
            })}
          </p>
        )}
      </div>
      <div className="shrink-0 border-t border-divider p-1">
        <PopoverClose
          render={
            <PopoverItem
              onClick={() => {
                openEditor();
              }}
            />
          }
        >
          <FolderPlus aria-hidden />
          {t(($) => {
            return $.projects.new;
          })}
        </PopoverClose>
      </div>
    </div>
  );
}

function ProjectPicker({
  project,
  picker,
  withDevice,
  compact,
  shape,
}: {
  compact?: boolean;
  withDevice?: boolean;
  shape: ButtonProps["shape"];
  project: Project | null;
  picker: ComposerProjectSignals;
}) {
  const { t } = useTranslation();
  const setSearch = useSet(picker.setSearch$);
  const label = t(($) => {
    return $.projects.selectProject;
  });
  return (
    <Popover
      onOpenChange={(open) => {
        if (open) {
          setSearch("");
        }
      }}
    >
      <PopoverTrigger
        render={
          <Button
            size="sm"
            variant="quiet"
            shape={shape}
            className={cn(
              "min-w-0 max-w-48 justify-start gap-1.5 px-2 font-normal data-[popup-open]:bg-state-hover data-[popup-open]:text-foreground",
              shape === "round" && "px-2.5",
              compact &&
                "shrink-0 @max-[20rem]/composer:px-1 composer-wide:shrink",
              project && "text-foreground",
            )}
          />
        }
      >
        <Folder
          aria-hidden
          className={withDevice ? "composer-wide:hidden" : undefined}
        />
        {project ? (
          <ProjectName project={project} />
        ) : (
          <span
            className={
              compact ? "sr-only composer-wide:not-sr-only" : undefined
            }
          >
            {t(($) => {
              return $.projects.project;
            })}
          </span>
        )}
        <DropdownChevron
          className={
            project || compact ? "hidden composer-wide:block" : undefined
          }
        />
      </PopoverTrigger>
      <PopoverContent
        side="top"
        align="start"
        aria-label={label}
        className="flex max-h-[min(26rem,var(--available-height))] w-88 max-w-[var(--available-width)] flex-col overflow-hidden p-0"
      >
        <ProjectOptions picker={picker} />
      </PopoverContent>
    </Popover>
  );
}

export function ComposerProjectRow({
  project,
  signals,
  compact,
  shape,
}: {
  compact: boolean;
  shape: ButtonProps["shape"];
  project: Project | null;
  signals: ComposerSignals;
}) {
  const picker = signals.project;
  if (project?.connectionId && project.path) {
    return (
      <div className="flex h-8 min-w-0 max-w-56 items-center gap-1 text-sm text-foreground @max-[20rem]/composer:gap-0">
        <BoundLocation
          projectId={project.id}
          connectionId={project.connectionId}
          path={project.path}
          signals={signals}
        />
        {picker ? (
          <ProjectPicker
            picker={picker}
            project={project}
            compact={compact}
            withDevice
            shape={shape}
          />
        ) : (
          <ProjectName project={project} />
        )}
      </div>
    );
  }
  if (picker) {
    return (
      <ProjectPicker
        picker={picker}
        project={project}
        compact={compact}
        shape={shape}
      />
    );
  }
  return project ? (
    <div className="flex h-8 min-w-0 max-w-48 items-center gap-1.5 px-2 text-sm text-muted-foreground">
      <Folder size={16} className="shrink-0" aria-hidden />
      <ProjectName project={project} />
    </div>
  ) : null;
}
