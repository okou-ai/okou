import type { FormEvent } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowUp,
  Check,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  Folder,
  FolderOpen,
  FolderSymlink,
  Laptop,
  Loader2,
  Plus,
  Terminal,
  X,
} from "lucide-react";
import type {
  ChatThreadWorkspace,
  WorkspaceDirectoryListing,
} from "@okouai/api-contracts/contracts/chat-threads";
import type {
  RemoteDeviceConnection,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
  Input,
  Popover,
  PopoverContent,
  PopoverTrigger,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  cn,
} from "@okouai/ui";
import { now } from "../../lib/time.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  recentWorkspaces$,
  threadWorkspaceEnabled$,
  type ComposerWorkspaceSignals,
  type WorkspaceDirectoryBrowseErrorCode,
  type WorkspaceDirectoryBrowseState,
  type WorkspacePopoverStep,
} from "../../signals/okou-page/thread-workspace.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  composerRemoteDeviceClock$,
  deviceAccessAllowed,
  mountRemoteDeviceDirectory$,
  remoteDeviceAccessPending$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

type WorkspaceStatus = "allowed" | "needs-access" | "unavailable";

interface DesktopDeviceOption {
  readonly device: RemoteDeviceDirectoryItem;
  readonly connection: RemoteDeviceConnection;
  readonly status: WorkspaceStatus;
}

function desktopDeviceOptions(
  devices: readonly RemoteDeviceDirectoryItem[],
  time: number,
): readonly DesktopDeviceOption[] {
  const options: DesktopDeviceOption[] = [];
  for (const device of devices) {
    const connection = device.connections.find((item) => {
      return item.kind === "desktop";
    });
    if (!connection) {
      continue;
    }
    const status: WorkspaceStatus = deviceAccessAllowed(device, time)
      ? "allowed"
      : "needs-access";
    options.push({ device, connection, status });
  }
  return options;
}

function folderBasename(rawPath: string): string {
  const trimmed = rawPath.trim().replace(/\/+$/, "");
  const parts = trimmed.split("/").filter(Boolean);
  return parts.length > 0 ? parts[parts.length - 1]! : trimmed;
}

function folderParent(rawPath: string): string {
  const trimmed = rawPath.trim().replace(/\/+$/, "");
  const parts = trimmed.split("/");
  if (parts.length <= 1) {
    return trimmed;
  }
  parts.pop();
  return parts.join("/") || "/";
}

function formatDisplayPath(rawPath: string, homePath: string): string {
  if (rawPath === homePath) {
    return "~";
  }
  if (homePath !== "/" && rawPath.startsWith(`${homePath}/`)) {
    return `~${rawPath.slice(homePath.length)}`;
  }
  return rawPath;
}

function activeBrowseListing(
  browse: WorkspaceDirectoryBrowseState,
  connectionId: string,
): WorkspaceDirectoryListing | null {
  if (browse.status === "idle" || browse.connectionId !== connectionId) {
    return null;
  }
  if (browse.status === "loaded") {
    return browse.listing;
  }
  return browse.previous;
}

function findDeviceOption(
  options: readonly DesktopDeviceOption[],
  connectionId: string | null,
): DesktopDeviceOption | null {
  if (!connectionId) {
    return null;
  }
  return (
    options.find((item) => {
      return item.connection.id === connectionId;
    }) ?? null
  );
}

function StatusDot({ status }: { readonly status: WorkspaceStatus }) {
  const tone =
    status === "allowed"
      ? "bg-emerald-600"
      : status === "needs-access"
        ? "bg-amber-500"
        : "bg-gray-500";
  return (
    <span
      className={cn("inline-block size-1.5 shrink-0 rounded-full", tone)}
      aria-hidden
    />
  );
}

function WorkspaceBoundMenu({
  workspace,
  deviceName,
  status,
  onChangeFolder,
  onSwitchComputer,
  onRemove,
}: {
  readonly workspace: ChatThreadWorkspace;
  readonly deviceName: string | null;
  readonly status: WorkspaceStatus;
  readonly onChangeFolder: () => void;
  readonly onSwitchComputer: () => void;
  readonly onRemove: () => void;
}) {
  const { t } = useTranslation();
  const folderName = folderBasename(workspace.path);
  const locationLine = deviceName
    ? `${deviceName} · ${workspace.path}`
    : workspace.path;
  return (
    <div className="flex flex-col gap-0.5">
      <div className="mb-1 rounded-lg border border-divider bg-gray-50 px-2.5 py-2">
        <div className="flex items-center gap-2">
          <Folder
            size={15}
            className="shrink-0 text-muted-foreground"
            aria-hidden
          />
          <span className="min-w-0 flex-1 truncate text-sm font-medium text-foreground">
            {folderName}
          </span>
          <StatusDot status={status} />
        </div>
        <p
          className="mt-0.5 truncate font-mono text-xs text-muted-foreground"
          title={locationLine}
        >
          {locationLine}
        </p>
      </div>
      <button
        type="button"
        onClick={onChangeFolder}
        className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover"
      >
        <FolderOpen
          size={15}
          className="shrink-0 text-muted-foreground"
          aria-hidden
        />
        <span className="truncate">
          {t(($) => {
            return $.chat.workspace.changeFolder;
          })}
        </span>
      </button>
      <button
        type="button"
        onClick={onSwitchComputer}
        className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover"
      >
        <Laptop
          size={15}
          className="shrink-0 text-muted-foreground"
          aria-hidden
        />
        <span className="truncate">
          {t(($) => {
            return $.chat.workspace.switchComputer;
          })}
        </span>
      </button>
      <div className="my-1 h-px bg-divider" />
      <button
        type="button"
        onClick={onRemove}
        className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover hover:text-destructive"
      >
        <X size={15} className="shrink-0" aria-hidden />
        <span className="truncate">
          {t(($) => {
            return $.chat.workspace.remove;
          })}
        </span>
      </button>
    </div>
  );
}

function WorkspaceDevicePicker({
  options,
  onSelectDevice,
  onConnectComputer,
}: {
  readonly options: readonly DesktopDeviceOption[];
  readonly onSelectDevice: (connectionId: string) => void;
  readonly onConnectComputer: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-0.5">
      <div className="px-2 py-1 text-xs font-medium text-muted-foreground">
        {t(($) => {
          return $.chat.workspace.chooseComputer;
        })}
      </div>
      {options.length === 0 ? (
        <p className="px-2 py-3 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.workspace.noComputers;
          })}
        </p>
      ) : (
        options.map((option) => {
          return (
            <button
              key={option.connection.id}
              type="button"
              onClick={() => {
                onSelectDevice(option.connection.id);
              }}
              className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover"
            >
              <Laptop
                size={15}
                className="shrink-0 text-muted-foreground"
                aria-hidden
              />
              <span className="min-w-0 flex-1 truncate">
                {option.device.displayName}
              </span>
              <StatusDot status={option.status} />
              <ChevronRight
                size={14}
                className="shrink-0 text-muted-foreground"
                aria-hidden
              />
            </button>
          );
        })
      )}
      <div className="my-1 h-px bg-divider" />
      <button
        type="button"
        onClick={onConnectComputer}
        className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover"
      >
        <Plus
          size={15}
          className="shrink-0 text-muted-foreground"
          aria-hidden
        />
        <span className="truncate">
          {t(($) => {
            return $.chat.workspace.connectComputer;
          })}
        </span>
      </button>
    </div>
  );
}

function WorkspaceBrowseError({
  code,
  canGoHome,
  onRetry,
  onGoHome,
}: {
  readonly code: WorkspaceDirectoryBrowseErrorCode;
  readonly canGoHome: boolean;
  readonly onRetry: () => void;
  readonly onGoHome: () => void;
}) {
  const { t } = useTranslation();
  const message =
    code === "offline"
      ? t(($) => {
          return $.chat.workspace.computerOffline;
        })
      : code === "unsupported"
        ? t(($) => {
            return $.chat.workspace.updateDesktopToBrowse;
          })
        : code === "permission-denied"
          ? t(($) => {
              return $.chat.workspace.permissionDenied;
            })
          : code === "not-found"
            ? t(($) => {
                return $.chat.workspace.folderNotFound;
              })
            : code === "timeout"
              ? t(($) => {
                  return $.chat.workspace.browseTimeout;
                })
              : t(($) => {
                  return $.chat.workspace.browseFailed;
                });

  return (
    <div className="rounded-lg border border-divider bg-gray-50 px-2.5 py-2">
      <p className="text-xs text-muted-foreground">{message}</p>
      {(code !== "unsupported" || canGoHome) && (
        <div className="mt-2 flex items-center gap-1.5">
          {code !== "unsupported" && (
            <Button type="button" size="sm" variant="neutral" onClick={onRetry}>
              {t(($) => {
                return $.chat.workspace.retry;
              })}
            </Button>
          )}
          {canGoHome && (
            <Button type="button" size="sm" variant="quiet" onClick={onGoHome}>
              {t(($) => {
                return $.chat.workspace.goHome;
              })}
            </Button>
          )}
        </div>
      )}
    </div>
  );
}

function WorkspaceAccessPrompt({
  accessPending,
  onAllowAccess,
}: {
  readonly accessPending: boolean;
  readonly onAllowAccess: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="rounded-lg border border-divider bg-gray-50 px-2.5 py-2">
      <p className="text-xs text-muted-foreground">
        {t(($) => {
          return $.chat.workspace.allowAccessPrompt;
        })}
      </p>
      <Button
        type="button"
        size="sm"
        variant="neutral"
        className="mt-2 w-full"
        disabled={accessPending}
        onClick={onAllowAccess}
      >
        {accessPending
          ? t(($) => {
              return $.chat.workspace.allowingAccess;
            })
          : t(($) => {
              return $.chat.workspace.allowForOneHour;
            })}
      </Button>
    </div>
  );
}

function WorkspaceDirectoryBar({
  listing,
  isLoading,
  onNavigateFolder,
}: {
  readonly listing: WorkspaceDirectoryListing;
  readonly isLoading: boolean;
  readonly onNavigateFolder: (path: string | null) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex items-center gap-1 rounded-lg bg-gray-50 px-1.5 py-1">
      <Button
        type="button"
        variant="quiet"
        size="icon-xs"
        disabled={listing.parentPath === null || isLoading}
        aria-label={t(($) => {
          return $.chat.workspace.upOneLevel;
        })}
        onClick={() => {
          if (listing.parentPath !== null) {
            onNavigateFolder(listing.parentPath);
          }
        }}
      >
        <ArrowUp size={14} aria-hidden />
      </Button>
      <span
        className="min-w-0 flex-1 truncate font-mono text-xs text-muted-foreground"
        title={listing.path}
      >
        {formatDisplayPath(listing.path, listing.homePath)}
      </span>
      {isLoading && (
        <Loader2
          size={13}
          className="shrink-0 animate-spin text-muted-foreground"
          aria-hidden
        />
      )}
    </div>
  );
}

function WorkspaceDirectoryEntries({
  listing,
  isLoading,
  onNavigateFolder,
  onPickPath,
}: {
  readonly listing: WorkspaceDirectoryListing;
  readonly isLoading: boolean;
  readonly onNavigateFolder: (path: string | null) => void;
  readonly onPickPath: (path: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <>
      <div
        className={cn(
          "flex max-h-52 flex-col gap-0.5 overflow-y-auto",
          isLoading && "pointer-events-none opacity-60",
        )}
      >
        {listing.directories.length === 0 ? (
          <p className="px-2 py-2.5 text-xs text-muted-foreground">
            {t(($) => {
              return $.chat.workspace.noSubfolders;
            })}
          </p>
        ) : (
          listing.directories.map((entry) => {
            return (
              <button
                key={entry.path}
                type="button"
                disabled={isLoading}
                onClick={() => {
                  onNavigateFolder(entry.path);
                }}
                className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover"
              >
                <Folder
                  size={15}
                  className="shrink-0 text-muted-foreground"
                  aria-hidden
                />
                <span className="min-w-0 flex-1 truncate">{entry.name}</span>
                <ChevronRight
                  size={14}
                  className="shrink-0 text-muted-foreground"
                  aria-hidden
                />
              </button>
            );
          })
        )}
        {listing.truncated && (
          <p className="px-2 py-1 text-xs text-muted-foreground">
            {t(
              ($) => {
                return $.chat.workspace.truncatedFolders;
              },
              { limit: listing.directories.length },
            )}
          </p>
        )}
      </div>
      <div className="pt-1">
        <Button
          type="button"
          size="sm"
          className="w-full"
          disabled={isLoading}
          onClick={() => {
            onPickPath(formatDisplayPath(listing.path, listing.homePath));
          }}
        >
          {t(($) => {
            return $.chat.workspace.useThisFolder;
          })}
        </Button>
      </div>
    </>
  );
}

function WorkspaceFolderBrowser({
  connectionId,
  accessAllowed,
  accessPending,
  drilledIn,
  browse,
  onAllowAccess,
  onNavigateFolder,
  onRetryBrowse,
  onPickPath,
}: {
  readonly connectionId: string;
  readonly accessAllowed: boolean;
  readonly accessPending: boolean;
  readonly drilledIn: boolean;
  readonly browse: WorkspaceDirectoryBrowseState;
  readonly onAllowAccess: () => void;
  readonly onNavigateFolder: (path: string | null) => void;
  readonly onRetryBrowse: () => void;
  readonly onPickPath: (path: string) => void;
}) {
  const { t } = useTranslation();
  const matchesConnection =
    browse.status !== "idle" && browse.connectionId === connectionId;
  const errorState =
    matchesConnection && browse.status === "error" ? browse : null;

  if (!accessAllowed || errorState?.code === "access-required") {
    return (
      <WorkspaceAccessPrompt
        accessPending={accessPending}
        onAllowAccess={onAllowAccess}
      />
    );
  }

  const listing = activeBrowseListing(browse, connectionId);
  const isLoading = matchesConnection && browse.status === "loading";

  return (
    <div className="flex flex-col gap-1">
      {!drilledIn && (
        <div className="px-2 py-0.5 text-xs font-medium text-muted-foreground">
          {t(($) => {
            return $.chat.workspace.folders;
          })}
        </div>
      )}
      {listing && (
        <WorkspaceDirectoryBar
          listing={listing}
          isLoading={isLoading}
          onNavigateFolder={onNavigateFolder}
        />
      )}
      {isLoading && !listing && (
        <div className="flex items-center gap-2 px-2 py-3 text-xs text-muted-foreground">
          <Loader2 size={14} className="shrink-0 animate-spin" aria-hidden />
          <span>
            {t(($) => {
              return $.chat.workspace.loadingFolders;
            })}
          </span>
        </div>
      )}
      {errorState && (
        <WorkspaceBrowseError
          code={errorState.code}
          canGoHome={errorState.requestedPath !== null}
          onRetry={onRetryBrowse}
          onGoHome={() => {
            onNavigateFolder(null);
          }}
        />
      )}
      {listing && !errorState && (
        <WorkspaceDirectoryEntries
          listing={listing}
          isLoading={isLoading}
          onNavigateFolder={onNavigateFolder}
          onPickPath={onPickPath}
        />
      )}
    </div>
  );
}

function WorkspaceFolderPicker({
  deviceName,
  connectionId,
  accessAllowed,
  accessPending,
  current,
  recent,
  browse,
  drilledIn,
  onBack,
  onAllowAccess,
  onNavigateFolder,
  onRetryBrowse,
  onPickPath,
  onOpenPathInput,
}: {
  readonly deviceName: string;
  readonly connectionId: string;
  readonly accessAllowed: boolean;
  readonly accessPending: boolean;
  readonly current: ChatThreadWorkspace | null;
  readonly recent: readonly ChatThreadWorkspace[];
  readonly browse: WorkspaceDirectoryBrowseState;
  readonly drilledIn: boolean;
  readonly onBack: () => void;
  readonly onAllowAccess: () => void;
  readonly onNavigateFolder: (path: string | null) => void;
  readonly onRetryBrowse: () => void;
  readonly onPickPath: (path: string) => void;
  readonly onOpenPathInput: () => void;
}) {
  const { t } = useTranslation();
  const deviceRecent = recent.filter((item) => {
    return item.connectionId === connectionId;
  });
  return (
    <div className="flex flex-col gap-0.5">
      <div className="flex items-center gap-1 pb-1">
        <Button
          type="button"
          variant="quiet"
          size="icon-xs"
          aria-label={t(($) => {
            return $.chat.workspace.back;
          })}
          onClick={onBack}
        >
          <ChevronLeft size={15} aria-hidden />
        </Button>
        <span className="min-w-0 flex-1 truncate text-sm font-medium text-foreground">
          {deviceName}
        </span>
      </div>
      {!drilledIn && deviceRecent.length > 0 && (
        <>
          <div className="px-2 py-1 text-xs font-medium text-muted-foreground">
            {t(($) => {
              return $.chat.workspace.recent;
            })}
          </div>
          {deviceRecent.map((item) => {
            const selected =
              current?.connectionId === connectionId &&
              current.path === item.path;
            return (
              <button
                key={item.path}
                type="button"
                onClick={() => {
                  onPickPath(item.path);
                }}
                className={cn(
                  "flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover",
                  selected && "bg-muted",
                )}
              >
                <Folder
                  size={15}
                  className="shrink-0 text-muted-foreground"
                  aria-hidden
                />
                <span className="min-w-0 flex-1 truncate">
                  {folderBasename(item.path)}
                </span>
                <span className="max-w-28 shrink-0 truncate font-mono text-xs text-muted-foreground">
                  {folderParent(item.path)}
                </span>
                {selected && (
                  <Check size={14} className="shrink-0 text-foreground" />
                )}
              </button>
            );
          })}
          <div className="my-1 h-px bg-divider" />
        </>
      )}
      <WorkspaceFolderBrowser
        connectionId={connectionId}
        accessAllowed={accessAllowed}
        accessPending={accessPending}
        drilledIn={drilledIn}
        browse={browse}
        onAllowAccess={onAllowAccess}
        onNavigateFolder={onNavigateFolder}
        onRetryBrowse={onRetryBrowse}
        onPickPath={onPickPath}
      />
      <div className="my-1 h-px bg-divider" />
      <button
        type="button"
        onClick={onOpenPathInput}
        className="flex w-full items-center gap-2 rounded-lg px-2 py-1.5 text-left text-sm text-foreground hover:bg-state-hover"
      >
        <Terminal
          size={15}
          className="shrink-0 text-muted-foreground"
          aria-hidden
        />
        <span className="truncate">
          {t(($) => {
            return $.chat.workspace.enterPath;
          })}
        </span>
      </button>
    </div>
  );
}

function WorkspacePathForm({
  deviceName,
  value,
  onChange,
  onBack,
  onSubmit,
}: {
  readonly deviceName: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
  readonly onBack: () => void;
  readonly onSubmit: (path: string) => void;
}) {
  const { t } = useTranslation();
  const trimmed = value.trim();

  function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!trimmed) {
      return;
    }
    onSubmit(trimmed);
  }

  return (
    <div className="flex flex-col gap-1.5">
      <div className="flex items-center gap-1">
        <Button
          type="button"
          variant="quiet"
          size="icon-xs"
          aria-label={t(($) => {
            return $.chat.workspace.back;
          })}
          onClick={onBack}
        >
          <ChevronLeft size={15} aria-hidden />
        </Button>
        <span className="min-w-0 flex-1 truncate text-sm font-medium text-foreground">
          {deviceName}
        </span>
      </div>
      <form onSubmit={handleSubmit} className="flex items-center gap-1.5 px-1">
        <Input
          type="text"
          value={value}
          onChange={(event) => {
            onChange(event.currentTarget.value);
          }}
          placeholder={t(($) => {
            return $.chat.workspace.pathPlaceholder;
          })}
          aria-label={t(($) => {
            return $.chat.workspace.pathLabel;
          })}
          className="h-8 flex-1 font-mono text-xs"
          autoFocus
        />
        <Button type="submit" size="sm" disabled={!trimmed}>
          {t(($) => {
            return $.chat.workspace.confirm;
          })}
        </Button>
      </form>
    </div>
  );
}

function WorkspaceTrigger({
  current,
  open,
  boundStatus,
  deviceName,
}: {
  readonly current: ChatThreadWorkspace | null;
  readonly open: boolean;
  readonly boundStatus: WorkspaceStatus;
  readonly deviceName: string | null;
}) {
  const { t } = useTranslation();
  if (!current) {
    const label = t(($) => {
      return $.chat.workspace.label;
    });
    return (
      <TooltipProvider delay={300}>
        <Tooltip>
          <TooltipTrigger
            render={
              <PopoverTrigger
                render={
                  <Button
                    type="button"
                    variant="quiet"
                    size="icon-sm"
                    iconSize="md"
                    className="shrink-0 data-popup-open:bg-state-hover data-popup-open:text-foreground"
                    aria-label={label}
                  />
                }
              >
                <FolderSymlink size={18} aria-hidden />
              </PopoverTrigger>
            }
          />
          {!open && <TooltipContent side="top">{label}</TooltipContent>}
        </Tooltip>
      </TooltipProvider>
    );
  }
  const statusNote =
    boundStatus === "needs-access"
      ? t(($) => {
          return $.chat.workspace.needsAccess;
        })
      : null;
  const tooltipText = [deviceName, current.path, statusNote]
    .filter(Boolean)
    .join(" · ");
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          render={
            <PopoverTrigger
              render={
                <Button
                  type="button"
                  variant="neutral"
                  size="sm"
                  className="h-8 max-w-64 shrink-0 gap-1.5 px-2.5 text-[13px] font-normal leading-5"
                  aria-label={t(
                    ($) => {
                      return $.chat.workspace.selectedLabel;
                    },
                    { name: folderBasename(current.path) },
                  )}
                />
              }
            >
              <FolderSymlink
                size={15}
                className="shrink-0 text-muted-foreground"
                aria-hidden
              />
              <StatusDot status={boundStatus} />
              <span className="min-w-0 truncate">
                {folderBasename(current.path)}
              </span>
              <ChevronDown
                size={12}
                className="shrink-0 text-muted-foreground"
                aria-hidden
              />
            </PopoverTrigger>
          }
        />
        {!open && tooltipText && (
          <TooltipContent side="top">{tooltipText}</TooltipContent>
        )}
      </Tooltip>
    </TooltipProvider>
  );
}

interface WorkspacePopoverBodyProps {
  readonly step: WorkspacePopoverStep;
  readonly current: ChatThreadWorkspace | null;
  readonly currentOption: DesktopDeviceOption | null;
  readonly activeOption: DesktopDeviceOption | null;
  readonly options: readonly DesktopDeviceOption[];
  readonly recent: readonly ChatThreadWorkspace[];
  readonly boundStatus: WorkspaceStatus;
  readonly pathDraft: string;
  readonly browse: WorkspaceDirectoryBrowseState;
  readonly drilledIn: boolean;
  readonly accessPending: boolean;
  readonly onSetStep: (step: WorkspacePopoverStep) => void;
  readonly onSelectDevice: (
    option: DesktopDeviceOption,
    initialPath: string | null,
  ) => void;
  readonly onAllowAccess: (
    option: DesktopDeviceOption,
    initialPath: string | null,
  ) => void;
  readonly onNavigateFolder: (
    connectionId: string,
    path: string | null,
  ) => void;
  readonly onRetryBrowse: (option: DesktopDeviceOption) => void;
  readonly onOpenPathInput: (initialPath: string) => void;
  readonly onPathChange: (value: string) => void;
  readonly onApplyWorkspace: (next: ChatThreadWorkspace | null) => void;
  readonly onConnectComputer: () => void;
}

function WorkspacePopoverBody(props: WorkspacePopoverBodyProps) {
  const {
    step,
    current,
    currentOption,
    activeOption,
    options,
    recent,
    boundStatus,
    pathDraft,
    browse,
    drilledIn,
    accessPending,
    onSetStep,
    onSelectDevice,
    onAllowAccess,
    onNavigateFolder,
    onRetryBrowse,
    onOpenPathInput,
    onPathChange,
    onApplyWorkspace,
    onConnectComputer,
  } = props;
  if (step === "bound" && current) {
    return (
      <WorkspaceBoundMenu
        workspace={current}
        deviceName={currentOption?.device.displayName ?? null}
        status={boundStatus}
        onChangeFolder={() => {
          if (currentOption) {
            onSelectDevice(currentOption, current.path);
          } else {
            onSetStep("devices");
          }
        }}
        onSwitchComputer={() => {
          onSetStep("devices");
        }}
        onRemove={() => {
          onApplyWorkspace(null);
        }}
      />
    );
  }
  if (step === "folders" && activeOption) {
    const initialPath =
      current?.connectionId === activeOption.connection.id
        ? current.path
        : null;
    const browsed = activeBrowseListing(browse, activeOption.connection.id);
    const pathInitial = browsed
      ? formatDisplayPath(browsed.path, browsed.homePath)
      : (initialPath ?? "");
    return (
      <WorkspaceFolderPicker
        deviceName={activeOption.device.displayName}
        connectionId={activeOption.connection.id}
        accessAllowed={activeOption.status === "allowed"}
        accessPending={accessPending}
        current={current}
        recent={recent}
        browse={browse}
        drilledIn={drilledIn}
        onBack={() => {
          onSetStep("devices");
        }}
        onAllowAccess={() => {
          onAllowAccess(activeOption, initialPath);
        }}
        onNavigateFolder={(nextPath) => {
          onNavigateFolder(activeOption.connection.id, nextPath);
        }}
        onRetryBrowse={() => {
          onRetryBrowse(activeOption);
        }}
        onPickPath={(path) => {
          onApplyWorkspace({ connectionId: activeOption.connection.id, path });
        }}
        onOpenPathInput={() => {
          onOpenPathInput(pathInitial);
        }}
      />
    );
  }
  if (step === "path" && activeOption) {
    return (
      <WorkspacePathForm
        deviceName={activeOption.device.displayName}
        value={pathDraft}
        onChange={onPathChange}
        onBack={() => {
          onSetStep("folders");
        }}
        onSubmit={(path) => {
          onApplyWorkspace({ connectionId: activeOption.connection.id, path });
        }}
      />
    );
  }
  return (
    <WorkspaceDevicePicker
      options={options}
      onSelectDevice={(connectionId) => {
        const option = findDeviceOption(options, connectionId);
        if (!option) {
          return;
        }
        const initialPath =
          current?.connectionId === option.connection.id ? current.path : null;
        onSelectDevice(option, initialPath);
      }}
      onConnectComputer={onConnectComputer}
    />
  );
}

function useWorkspacePopoverState(workspaceSignals: ComposerWorkspaceSignals) {
  const { ui } = workspaceSignals;
  const pageSignal = useGet(pageSignal$);
  const current = useLastResolved(workspaceSignals.workspace$) ?? null;
  const devices = useLastResolved(remoteDeviceDirectory$) ?? [];
  const recent = useLastResolved(recentWorkspaces$) ?? [];
  const pendingAccessIds = useGet(remoteDeviceAccessPending$);
  const open = useGet(ui.open$);
  const step = useGet(ui.step$);
  const selectedConnectionId = useGet(ui.selectedConnectionId$);
  const pathDraft = useGet(ui.pathDraft$);
  const browse = useGet(ui.browse$);
  const drilledIn = useGet(ui.drilledIn$);
  useGet(composerRemoteDeviceClock$);

  const options = desktopDeviceOptions(devices, now());
  const currentOption = findDeviceOption(
    options,
    current?.connectionId ?? null,
  );
  const activeOption = findDeviceOption(
    options,
    selectedConnectionId ??
      current?.connectionId ??
      options[0]?.connection.id ??
      null,
  );
  const boundStatus: WorkspaceStatus = currentOption?.status ?? "unavailable";
  const accessPending = activeOption
    ? pendingAccessIds.has(activeOption.device.id)
    : false;

  return {
    pageSignal,
    current,
    recent,
    open,
    step,
    pathDraft,
    browse,
    drilledIn,
    options,
    currentOption,
    activeOption,
    boundStatus,
    accessPending,
  };
}

function ComposerWorkspacePopover({
  workspaceSignals,
  signals,
}: {
  readonly workspaceSignals: ComposerWorkspaceSignals;
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const { ui } = workspaceSignals;
  const setWorkspace = useSet(workspaceSignals.setWorkspace$);
  const setDownloadOpen = useSet(
    signals.computer.setComputerUseDownloadDialogOpen$,
  );
  const mountDirectory = useSet(mountRemoteDeviceDirectory$);
  const setOpen = useSet(ui.setOpen$);
  const setStep = useSet(ui.setStep$);
  const selectDevice = useSet(ui.selectDevice$);
  const browseDirectory = useSet(ui.browseDirectory$);
  const allowAccessAndBrowse = useSet(ui.allowAccessAndBrowse$);
  const openPathInput = useSet(ui.openPathInput$);
  const setPathDraft = useSet(ui.setPathDraft$);
  const view = useWorkspacePopoverState(workspaceSignals);

  function applyWorkspace(next: ChatThreadWorkspace | null) {
    setOpen(false, next);
    detach(setWorkspace(next, view.pageSignal), Reason.DomCallback);
  }

  return (
    <span ref={mountDirectory} className="inline-flex shrink-0 items-center">
      <Popover
        open={view.open}
        onOpenChange={(nextOpen) => {
          setOpen(nextOpen, view.current);
        }}
      >
        <WorkspaceTrigger
          current={view.current}
          open={view.open}
          boundStatus={view.boundStatus}
          deviceName={view.currentOption?.device.displayName ?? null}
        />
        <PopoverContent
          side="top"
          align="start"
          sideOffset={8}
          aria-label={t(($) => {
            return $.chat.workspace.label;
          })}
          className="w-80 max-w-[var(--available-width)] p-1.5"
        >
          <WorkspacePopoverBody
            step={view.step}
            current={view.current}
            currentOption={view.currentOption}
            activeOption={view.activeOption}
            options={view.options}
            recent={view.recent}
            boundStatus={view.boundStatus}
            pathDraft={view.pathDraft}
            browse={view.browse}
            drilledIn={view.drilledIn}
            accessPending={view.accessPending}
            onSetStep={setStep}
            onSelectDevice={(option, initialPath) => {
              detach(
                selectDevice(
                  option.connection.id,
                  initialPath,
                  option.status === "allowed",
                  view.pageSignal,
                ),
                Reason.DomCallback,
              );
            }}
            onAllowAccess={(option, initialPath) => {
              detach(
                allowAccessAndBrowse(
                  option.device.id,
                  option.connection.id,
                  initialPath,
                  view.pageSignal,
                ),
                Reason.DomCallback,
              );
            }}
            onNavigateFolder={(connectionId, nextPath) => {
              detach(
                browseDirectory(connectionId, nextPath, true, view.pageSignal),
                Reason.DomCallback,
              );
            }}
            onRetryBrowse={(option) => {
              const retryPath =
                view.browse.status === "error" &&
                view.browse.connectionId === option.connection.id
                  ? view.browse.requestedPath
                  : view.current?.connectionId === option.connection.id
                    ? view.current.path
                    : null;
              detach(
                browseDirectory(
                  option.connection.id,
                  retryPath,
                  view.drilledIn,
                  view.pageSignal,
                ),
                Reason.DomCallback,
              );
            }}
            onOpenPathInput={openPathInput}
            onPathChange={setPathDraft}
            onApplyWorkspace={applyWorkspace}
            onConnectComputer={() => {
              setOpen(false, view.current);
              setDownloadOpen(true);
            }}
          />
        </PopoverContent>
      </Popover>
    </span>
  );
}

/**
 * Composer workspace entry point, gated by `FeatureSwitchKey.ThreadWorkspace`.
 * Records a Desktop computer and folder path on the thread without granting
 * device access authorization.
 */
export function ComposerWorkspaceControl({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const enabled = useLastResolved(threadWorkspaceEnabled$) ?? false;
  if (!enabled || !signals.workspace) {
    return null;
  }
  return (
    <ComposerWorkspacePopover
      workspaceSignals={signals.workspace}
      signals={signals}
    />
  );
}
