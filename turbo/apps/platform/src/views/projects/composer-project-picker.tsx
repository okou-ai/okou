import { ProjectComputer } from "../okou-page/remote-device-directory.tsx";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { nodeSidebarEnabled$ } from "../../signals/remote-node.ts";
import { FolderDeviceMenu } from "./folder-device-menu.tsx";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { folderBasename, projectDevice } from "./composer-project.tsx";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Button,
  Input,
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverSeparator,
  PopoverTrigger,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  Check,
  ChevronDown,
  CircleDashed,
  Folder,
  FolderPlus,
  Laptop,
  Search,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import type { ComposerProjectSignals } from "../../signals/projects/composer-project.ts";
import {
  formatDisplayPath,
  projectHomes$,
} from "../../signals/projects/project-path.ts";
import { openProjectEditor$ } from "../../signals/projects/project-ui.ts";
import { projects$ } from "../../signals/projects/projects.ts";
import {
  mountRemoteHostStatus$,
  mountRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function useProjectPicker() {
  return (
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.ComposerProjectPicker
    ] === true
  );
}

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
  connectionId,
  path,
  signals,
}: {
  signals?: ComposerSignals;
  connectionId: string;
  path: string;
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const homes = useLastResolved(projectHomes$);
  const mount = useSet(mountRemoteDeviceDirectory$);
  const device = projectDevice(devices, connectionId);
  const monitor = useSet(mountRemoteHostStatus$);
  const displayPath = formatDisplayPath(path, homes?.[connectionId]);
  const label = device ? `${device.displayName} · ${displayPath}` : displayPath;
  return (
    <span className={signals ? "flex shrink-0" : "flex min-w-0"} ref={mount}>
      {signals ? (
        <span ref={monitor} className="flex">
          {device ? (
            <FolderDeviceMenu
              signals={signals.folderAccess}
              threadId={signals.threadId}
              connectionId={connectionId}
              device={device}
              path={displayPath}
              cwd={path}
            >
              <ProjectComputer connectionId={connectionId} title={label} />
              <span className="sr-only">{label}</span>
            </FolderDeviceMenu>
          ) : (
            <ProjectComputer connectionId={connectionId} title={label} />
          )}
        </span>
      ) : (
        <ProjectLocation path={displayPath} device={device?.displayName} />
      )}
    </span>
  );
}

function ProjectSummary({
  project,
  nameOnly,
}: {
  project: Project;
  nameOnly?: boolean;
}) {
  const { connectionId, path } = project;
  return (
    <>
      {!nameOnly && <Folder size={16} className="shrink-0" aria-hidden />}
      <span
        className={
          !nameOnly && connectionId && path
            ? "max-w-[50%] shrink-0 truncate"
            : "truncate"
        }
      >
        {project.name}
      </span>
      {!nameOnly && connectionId && path && (
        <>
          <span aria-hidden className="h-4 w-px shrink-0 bg-divider" />
          <BoundLocation connectionId={connectionId} path={path} />
        </>
      )}
    </>
  );
}

function ProjectOptions({ picker }: { picker: ComposerProjectSignals }) {
  const { t } = useTranslation();
  const projects = useGet(projects$);
  const homes = useLastResolved(projectHomes$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const mount = useSet(mountRemoteDeviceDirectory$);
  const search = useGet(picker.search$);
  const setSearch = useSet(picker.setSearch$);
  const select = useSet(picker.select$);
  const signal = useGet(pageSignal$);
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
    <div ref={mount} className="flex min-h-0 flex-col">
      <div className="relative mx-2">
        <Search
          size={16}
          aria-hidden
          className="absolute top-1/2 left-0 -translate-y-1/2 text-muted-foreground"
        />
        <Input
          type="search"
          value={search}
          aria-label={placeholder}
          placeholder={placeholder}
          className="border-0 bg-transparent pl-6 shadow-none"
          onChange={(event) => {
            setSearch(event.currentTarget.value);
          }}
        />
      </div>
      <PopoverSeparator />
      <div className="min-h-0 overflow-y-auto">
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
      <PopoverSeparator />
      <PopoverClose
        render={
          <PopoverItem
            className="shrink-0"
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
  );
}

function ProjectPicker({
  project,
  picker,
  nameOnly,
}: {
  nameOnly?: boolean;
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
            className="min-w-0 justify-start gap-2 px-2 text-foreground data-[popup-open]:bg-state-hover"
          />
        }
      >
        {project ? (
          <ProjectSummary project={project} nameOnly={nameOnly} />
        ) : (
          <>
            <Folder aria-hidden />
            {t(($) => {
              return $.projects.project;
            })}
          </>
        )}
        <ChevronDown size={12} aria-hidden />
      </PopoverTrigger>
      <PopoverContent
        side="top"
        align="start"
        aria-label={label}
        className="flex max-h-[min(26rem,var(--available-height))] w-88 max-w-[var(--available-width)] flex-col p-1"
      >
        <ProjectOptions picker={picker} />
      </PopoverContent>
    </Popover>
  );
}

export function ComposerProjectRow({
  project,
  signals,
}: {
  project: Project | null;
  signals: ComposerSignals;
}) {
  const picker = signals.project;
  const sidebar = useLastResolved(nodeSidebarEnabled$);
  if (sidebar && project?.connectionId && project.path) {
    return (
      <div className="flex h-8 min-w-0 items-center gap-1 text-sm">
        <BoundLocation
          connectionId={project.connectionId}
          path={project.path}
          signals={signals}
        />
        {picker ? (
          <ProjectPicker picker={picker} project={project} nameOnly />
        ) : (
          <ProjectSummary project={project} nameOnly />
        )}
      </div>
    );
  }
  if (picker) {
    return <ProjectPicker picker={picker} project={project} />;
  }
  return project ? (
    <div className="flex h-8 min-w-0 items-center gap-2 px-2 text-sm">
      <ProjectSummary project={project} />
    </div>
  ) : null;
}
