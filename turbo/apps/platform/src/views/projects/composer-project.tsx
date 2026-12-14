import { FolderDeviceMenu } from "./folder-device-menu.tsx";
import { detach, Reason } from "../../signals/utils.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ChevronDown, Folder, FolderPlus, Laptop, X } from "lucide-react";
import type { Project } from "@okouai/api-contracts/validators/projects";
import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import {
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  cn,
} from "@okouai/ui";
import { now } from "../../lib/time.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  composerProjectAvailable,
  type ComposerProjectSignals,
} from "../../signals/projects/composer-project.ts";
import { openProjectEditor$ } from "../../signals/projects/project-ui.ts";
import { projects$ } from "../../signals/projects/projects.ts";
import {
  composerRemoteDeviceClock$,
  deviceAccessAllowed,
  mountRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import type { ComposerAddMenuItem } from "../okou-page/composer-add-menu.tsx";
import { ComposerChoiceChip } from "../okou-page/composer-create.tsx";
import { ProjectFolderIcon, projectNameParts } from "./project-icon.tsx";

type LocalFolderAccessStatus = "allowed" | "needs-access" | "unavailable";

interface ResolvedLocalFolderDevice {
  readonly device?: RemoteDeviceDirectoryItem;
  readonly status: LocalFolderAccessStatus;
}

export function folderBasename(rawPath: string): string {
  const trimmed = rawPath.trim().replace(/\/+$/, "");
  const parts = trimmed.split("/").filter(Boolean);
  return parts.length > 0 ? parts[parts.length - 1]! : trimmed;
}

export function projectDevice(
  devices: readonly RemoteDeviceDirectoryItem[] | undefined,
  connectionId: string | null | undefined,
) {
  return devices?.find((device) => {
    return device.connections.some((connection) => {
      return connection.kind === "desktop" && connection.id === connectionId;
    });
  });
}

function resolveLocalFolderDevice(
  devices: readonly RemoteDeviceDirectoryItem[] | undefined,
  connectionId: string,
  time: number,
): ResolvedLocalFolderDevice {
  const matched = projectDevice(devices, connectionId);
  if (!matched) {
    return { status: "unavailable" };
  }
  return {
    device: matched,
    status:
      matched.ownerAccess || deviceAccessAllowed(matched, time, "fs")
        ? "allowed"
        : "needs-access",
  };
}

function LocalFolderStatusDot({
  status,
}: {
  readonly status: LocalFolderAccessStatus;
}) {
  return (
    <span
      className={cn(
        "inline-block size-1.5 shrink-0 rounded-full",
        status === "allowed"
          ? "bg-emerald-600"
          : status === "needs-access"
            ? "bg-amber-500"
            : "bg-muted-foreground/50",
      )}
      aria-hidden="true"
    />
  );
}

function LocalFolderTooltipBody({
  deviceName,
  path,
  status,
}: {
  readonly deviceName: string | null;
  readonly path: string;
  readonly status: LocalFolderAccessStatus;
}) {
  const { t } = useTranslation();
  const statusLabel =
    status === "allowed"
      ? t(($) => {
          return $.projects.localFolderAccessActive;
        })
      : status === "needs-access"
        ? t(($) => {
            return $.projects.localFolderNeedsAccess;
          })
        : t(($) => {
            return $.projects.localFolderUnavailable;
          });
  return (
    <div className="flex max-w-xs flex-col gap-0.5 text-left">
      <span className="break-all font-medium">
        {deviceName ? `${deviceName} · ${path}` : path}
      </span>
      <span className="text-[11px] opacity-80">{statusLabel}</span>
    </div>
  );
}

function useComposerProjectAvailable(
  project: ComposerProjectSignals | undefined,
): boolean {
  return useLastResolved(composerProjectAvailable(project)) ?? false;
}

/**
 * The submenu's rows. A new Project opens once it is named; the current one is
 * marked and cannot be picked again, and leaving it is the last row.
 */
function ComposerProjectMenuItems({
  project,
}: {
  readonly project: ComposerProjectSignals;
}) {
  const { t } = useTranslation();
  const projects = useGet(projects$);
  const select = useSet(project.select$);
  const pageSignal = useGet(pageSignal$);
  const openEditor = useSet(openProjectEditor$);
  return (
    <>
      <DropdownMenuItem
        onClick={() => {
          openEditor();
        }}
      >
        <FolderPlus className="text-muted-foreground" aria-hidden="true" />
        {t(($) => {
          return $.projects.new;
        })}
      </DropdownMenuItem>
      {projects.length > 0 && (
        <>
          <DropdownMenuSeparator />
          <DropdownMenuRadioGroup
            value={project.projectId ?? null}
            onValueChange={(next: string) => {
              if (next !== project.projectId) {
                detach(select(next, pageSignal), Reason.DomCallback);
              }
            }}
          >
            {projects.map((item) => {
              const current = item.id === project.projectId;
              return (
                <DropdownMenuRadioItem
                  key={item.id}
                  value={item.id}
                  disabled={current}
                  closeOnClick
                >
                  <ProjectFolderIcon
                    name={item.name}
                    folderClassName="text-muted-foreground"
                  />
                  <span className="min-w-0 flex-1 truncate">
                    {projectNameParts(item.name).text}
                  </span>
                  <DropdownMenuRadioItemIndicator />
                </DropdownMenuRadioItem>
              );
            })}
          </DropdownMenuRadioGroup>
        </>
      )}
      {project.projectId && (
        <>
          <DropdownMenuSeparator />
          <DropdownMenuItem
            onClick={() => {
              detach(select(null, pageSignal), Reason.DomCallback);
            }}
          >
            <X className="text-muted-foreground" aria-hidden="true" />
            {t(($) => {
              return $.projects.remove;
            })}
          </DropdownMenuItem>
        </>
      )}
    </>
  );
}

/** The `+` menu's Project row, on a new chat that can start in a Project. */
export function useComposerProjectMenuItem(
  signals: ComposerSignals,
): ComposerAddMenuItem | null {
  const { t } = useTranslation();
  const available = useComposerProjectAvailable(signals.project);
  if (!signals.project || !available) {
    return null;
  }
  return {
    id: "project",
    Icon: Folder,
    label: t(($) => {
      return $.projects.project;
    }),
    submenu: <ComposerProjectMenuItems project={signals.project} />,
  };
}

function ComposerSegmentedProjectChip({
  project,
  connectionId,
  path,
  onRemove,
}: {
  readonly project: Project;
  readonly connectionId: string;
  readonly path: string;
  readonly onRemove: () => void;
}) {
  const { t } = useTranslation();
  const devices = useLastResolved(remoteDeviceDirectory$);
  useGet(composerRemoteDeviceClock$);
  const mountRemoteDirectory = useSet(mountRemoteDeviceDirectory$);
  const resolved = resolveLocalFolderDevice(devices, connectionId, now());
  const folderName = folderBasename(path);
  const removeLabel = t(
    ($) => {
      return $.projects.removeFromNewChat;
    },
    { name: project.name },
  );
  return (
    <>
      <div className="h-5 w-px shrink-0 bg-divider/60" aria-hidden />
      <div
        ref={mountRemoteDirectory}
        className="inline-flex h-8 min-w-0 max-w-full shrink-0 items-center overflow-hidden rounded-lg border border-control-border bg-control-surface text-[13px] font-normal leading-5"
      >
        <button
          type="button"
          className="group inline-flex h-full min-w-0 items-center gap-2 px-2.5 text-foreground transition-colors hover:bg-state-hover-overlay active:bg-state-pressed-overlay focus-visible:bg-state-hover focus-visible:text-foreground focus-visible:outline-none"
          aria-label={removeLabel}
          onClick={onRemove}
        >
          <span className="relative inline-flex size-4 shrink-0 items-center justify-center text-muted-foreground">
            <span
              className="flex transition-opacity group-hover:opacity-0"
              aria-hidden
            >
              <ProjectFolderIcon name={project.name} />
            </span>
            <X
              size={16}
              className="absolute opacity-0 transition-opacity group-hover:opacity-100"
              aria-hidden
            />
          </span>
          <span className="max-w-36 truncate">
            {projectNameParts(project.name).text}
          </span>
        </button>
        <TooltipProvider delay={200}>
          <Tooltip>
            <TooltipTrigger
              render={
                <span
                  data-testid="composer-project-local-folder"
                  className="inline-flex h-full min-w-0 cursor-default select-none items-center gap-1.5 border-l border-border bg-muted/30 px-2.5 text-muted-foreground"
                >
                  <LocalFolderStatusDot status={resolved.status} />
                  <span className="max-w-32 truncate">{folderName}</span>
                </span>
              }
            />
            <TooltipContent side="top">
              <LocalFolderTooltipBody
                deviceName={resolved.device?.displayName ?? null}
                path={path}
                status={resolved.status}
              />
            </TooltipContent>
          </Tooltip>
        </TooltipProvider>
      </div>
    </>
  );
}

function ComposerProjectChip({
  project,
}: {
  readonly project: ComposerProjectSignals;
}) {
  const { t } = useTranslation();
  const available = useComposerProjectAvailable(project);
  const projects = useGet(projects$);
  const select = useSet(project.select$);
  const pageSignal = useGet(pageSignal$);
  const current = projects.find((item) => {
    return item.id === project.projectId;
  });
  if (!available || !current) {
    return null;
  }
  const onRemove = () => {
    detach(select(null, pageSignal), Reason.DomCallback);
  };
  if (current.connectionId && current.path) {
    return (
      <ComposerSegmentedProjectChip
        project={current}
        connectionId={current.connectionId}
        path={current.path}
        onRemove={onRemove}
      />
    );
  }
  return (
    <>
      <div className="h-5 w-px shrink-0 bg-divider/60" aria-hidden />
      <ComposerChoiceChip
        icon={<ProjectFolderIcon name={current.name} />}
        label={projectNameParts(current.name).text}
        labelClassName="max-w-40 truncate"
        removeLabel={t(
          ($) => {
            return $.projects.removeFromNewChat;
          },
          { name: current.name },
        )}
        onRemove={onRemove}
      />
    </>
  );
}

function ComposerLocalFolderPill({
  signals,
  connectionId,
  path,
}: {
  readonly signals: ComposerSignals;
  readonly connectionId: string;
  readonly path: string;
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  useGet(composerRemoteDeviceClock$);
  const mountRemoteDirectory = useSet(mountRemoteDeviceDirectory$);
  const resolved = resolveLocalFolderDevice(devices, connectionId, now());
  const folderName = folderBasename(path);
  const { device } = resolved;
  const interactive = Boolean(device && signals.threadId);
  const pill = (
    <span
      data-testid="composer-project-local-folder"
      className={cn(
        "inline-flex h-8 min-w-0 max-w-full shrink-0 select-none items-center gap-1.5 rounded-lg border border-control-border bg-muted/30 px-2.5 text-[13px] font-normal leading-5 text-muted-foreground",
        interactive && "hover:bg-state-hover",
      )}
    >
      <Laptop size={14} className="shrink-0" aria-hidden />
      <LocalFolderStatusDot status={resolved.status} />
      <span className="max-w-40 truncate">{folderName}</span>
      {interactive && (
        <ChevronDown
          size={13}
          aria-hidden
          className="group-data-[popup-open]:rotate-180"
        />
      )}
    </span>
  );
  return (
    <span ref={mountRemoteDirectory} className="inline-flex min-w-0 shrink-0">
      <TooltipProvider delay={200}>
        <Tooltip>
          {device && signals.threadId ? (
            <FolderDeviceMenu
              signals={signals.folderAccess}
              threadId={signals.threadId}
              connectionId={connectionId}
              device={device}
            >
              {pill}
            </FolderDeviceMenu>
          ) : (
            <TooltipTrigger render={pill} />
          )}
          <TooltipContent side="top">
            <LocalFolderTooltipBody
              deviceName={resolved.device?.displayName ?? null}
              path={path}
              status={resolved.status}
            />
          </TooltipContent>
        </Tooltip>
      </TooltipProvider>
    </span>
  );
}

function ComposerThreadLocalFolderChip({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const localProject = useGet(signals.localProject$);
  if (!localProject?.connectionId || !localProject.path) {
    return null;
  }
  return (
    <ComposerLocalFolderPill
      signals={signals}
      connectionId={localProject.connectionId}
      path={localProject.path}
    />
  );
}

/**
 * On a new chat in a Project, renders the removable Project chip (segmented
 * with a read-only local-folder badge when the Project binds a Desktop folder).
 * Inside an existing thread belonging to a local-folder Project, renders a
 * local-folder menu in the same toolbar slot.
 */
export function ComposerProjectControl({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  if (signals.project?.projectId) {
    return <ComposerProjectChip project={signals.project} />;
  }
  return <ComposerThreadLocalFolderChip signals={signals} />;
}
