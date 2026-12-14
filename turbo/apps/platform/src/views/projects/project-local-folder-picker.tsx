import { nodeSidebarEnabled$ } from "../../signals/remote-node.ts";
import { now } from "../../lib/time.ts";
import {
  DeviceIdentity,
  useDeviceHost,
  useDeviceExpiry,
} from "../okou-page/remote-device-directory.tsx";
import { ServiceDialogContent } from "../okou-page/remote-service-permissions.tsx";
import { formatDisplayPath } from "../../signals/projects/project-path.ts";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowUp,
  CornerDownLeft,
  ChevronLeft,
  ChevronRight,
  Folder,
  Laptop,
  Loader2,
  Pencil,
  X,
} from "lucide-react";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import type {
  RemoteDeviceConnection,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import type { Project } from "@okouai/api-contracts/validators/projects";
import {
  Dialog,
  DialogTrigger,
  Button,
  Input,
  Combobox,
  CommandInput,
  CommandList,
  CommandItem,
  CommandEmpty,
  MENU_ROW_HEIGHT_CLASS,
  cn,
  ScrollArea,
  ScrollBar,
} from "@okouai/ui";
import type {
  WorkspaceDirectoryBrowseErrorCode,
  WorkspaceDirectoryBrowseState,
} from "../../signals/okou-page/thread-workspace.ts";
import {
  projectEditorFolder$,
  projectEditorFolderBrowser,
  projectEditorName$,
  setProjectEditorFolder$,
  setProjectEditorName$,
  type ProjectEditorFolder,
} from "../../signals/projects/project-ui.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  currentServiceAction,
  mountRemoteHostStatus$,
  mountRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

interface DesktopDeviceOption {
  readonly device: RemoteDeviceDirectoryItem;
  readonly connection: RemoteDeviceConnection;
}

function desktopDeviceOptions(
  devices: readonly RemoteDeviceDirectoryItem[],
): readonly DesktopDeviceOption[] {
  const options: DesktopDeviceOption[] = [];
  for (const device of devices) {
    const connection = device.connections.find((item) => {
      return item.kind === "desktop";
    });
    if (!connection) {
      continue;
    }
    options.push({
      device,
      connection,
    });
  }
  return options;
}

function folderBasename(rawPath: string): string {
  const trimmed = rawPath.trim().replace(/\/+$/, "");
  const parts = trimmed.split("/").filter(Boolean);
  return parts.length > 0 ? parts[parts.length - 1]! : trimmed;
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

function BrowseErrorText({
  code,
}: {
  readonly code: WorkspaceDirectoryBrowseErrorCode;
}) {
  const { t } = useTranslation();
  if (code === "offline") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.computerOffline;
        })}
      </>
    );
  }
  if (code === "unsupported") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.updateDesktopToBrowse;
        })}
      </>
    );
  }
  if (code === "permission-denied") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.permissionDenied;
        })}
      </>
    );
  }
  if (code === "not-found") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.folderNotFound;
        })}
      </>
    );
  }
  if (code === "timeout") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.browseTimeout;
        })}
      </>
    );
  }
  return (
    <>
      {t(($) => {
        return $.chat.workspace.browseFailed;
      })}
    </>
  );
}

function CancelFolderPicker() {
  const { t } = useTranslation();
  const reset = useSet(projectEditorFolderBrowser.reset$);
  return (
    <Button
      type="button"
      variant="quiet"
      onClick={() => {
        reset();
      }}
    >
      {t(($) => {
        return $.chat.actions.cancel;
      })}
    </Button>
  );
}

function FolderNode({
  option,
  onSelect,
}: {
  readonly option: DesktopDeviceOption;
  readonly onSelect: () => void;
}) {
  const { t } = useTranslation();
  const { device, connection } = option;
  const offline = useDeviceHost(connection)?.status === "offline";
  const policy = device.services?.find((item) => {
    return item.service === "fs";
  });
  const action = policy && currentServiceAction(policy, now());
  const needsGrant = action && action !== "allow";
  const button = (
    <CommandItem
      value={option}
      disabled={offline}
      className={cn(MENU_ROW_HEIGHT_CLASS, "gap-2 px-3")}
      onClick={needsGrant ? undefined : onSelect}
    >
      <DeviceIdentity
        listRow
        device={device}
        paired={connection}
        className="flex-1 min-w-0"
      />
      <span className="text-xs text-muted-foreground">
        {t(($) => {
          return offline
            ? $.remoteDevices.offline
            : action === "ask"
              ? $.remoteDevices.ask
              : action === "deny"
                ? $.connectors.permissions.actions.deny
                : action === "allow"
                  ? $.auditHistory.detail.accessAllowed
                  : $.projects.selectFolder;
        })}
      </span>
      <ChevronRight size={14} />
    </CommandItem>
  );
  return (
    <Dialog>
      {needsGrant && !offline ? (
        <DialogTrigger nativeButton={false} role="option" render={button} />
      ) : (
        button
      )}
      <ServiceDialogContent
        device={device}
        selectFolder={offline ? undefined : onSelect}
      />
    </Dialog>
  );
}

function DeviceListStep({
  options,
  onSelectDevice,
}: {
  readonly options: readonly DesktopDeviceOption[];
  readonly onSelectDevice: (option: DesktopDeviceOption) => void;
}) {
  const { t } = useTranslation();
  const sidebar = useLastResolved(nodeSidebarEnabled$);
  const monitor = useSet(mountRemoteHostStatus$);
  const expiry = useDeviceExpiry(
    sidebar
      ? options.map((item) => {
          return item.device;
        })
      : undefined,
  );
  const search = t(($) => {
    return $.chat.workspace.searchComputers;
  });
  return (
    <Combobox
      inline
      open
      autoHighlight="always"
      items={options}
      itemToStringValue={(option) => {
        return option.device.displayName;
      }}
    >
      <CommandInput autoFocus aria-label={search} placeholder={search} />
      <div
        ref={sidebar ? monitor : undefined}
        className="-mx-3 flex h-68 flex-col border-t border-divider pt-2"
      >
        {expiry}
        <CommandEmpty className="empty:py-0">
          {options.length === 0
            ? t(($) => {
                return $.chat.workspace.noComputers;
              })
            : t(($) => {
                return $.remoteDevices.noMatches;
              })}
        </CommandEmpty>
        <ScrollArea.Root className="min-h-0 flex-1">
          <CommandList
            render={<ScrollArea.Viewport focusable={false} />}
            aria-label={search}
            className="h-full max-h-full overscroll-contain"
          >
            {(option: DesktopDeviceOption) => {
              return sidebar ? (
                <FolderNode
                  key={option.connection.id}
                  option={option}
                  onSelect={() => {
                    onSelectDevice(option);
                  }}
                />
              ) : (
                <CommandItem
                  key={option.connection.id}
                  value={option}
                  className={cn(MENU_ROW_HEIGHT_CLASS, "group gap-3 px-3")}
                  onClick={() => {
                    onSelectDevice(option);
                  }}
                >
                  <Laptop
                    size={16}
                    className="shrink-0 text-muted-foreground"
                  />
                  <span className="min-w-0 flex-1 truncate">
                    {option.device.displayName}
                  </span>
                  <CornerDownLeft
                    size={14}
                    className="invisible shrink-0 text-muted-foreground group-data-highlighted:visible"
                  />
                </CommandItem>
              );
            }}
          </CommandList>
          <ScrollBar />
        </ScrollArea.Root>
      </div>
    </Combobox>
  );
}

interface FolderListingBodyProps {
  readonly listing: WorkspaceDirectoryListing | null;
  readonly loading: boolean;
  readonly error: Extract<
    WorkspaceDirectoryBrowseState,
    { status: "error" }
  > | null;
  readonly onOpenFolder: (path: string | null) => void;
  readonly onRetry: () => void;
  readonly onConfirmFolder: (path: string) => void;
}

function FolderListingBody({
  listing,
  loading,
  error,
  onOpenFolder,
  onRetry,
  onConfirmFolder,
}: FolderListingBodyProps) {
  const { t } = useTranslation();
  return (
    <>
      {error && (
        <div className="flex items-center justify-between gap-2 px-1 py-1.5 text-sm text-destructive">
          <span>
            <BrowseErrorText code={error.code} />
          </span>
          <Button type="button" variant="outline" size="sm" onClick={onRetry}>
            {t(($) => {
              return $.chat.workspace.retry;
            })}
          </Button>
        </div>
      )}
      {!listing && loading && (
        <div className="flex items-center gap-2 px-2 py-3 text-sm text-muted-foreground">
          <Loader2 size={14} className="animate-spin" />
          <span>
            {t(($) => {
              return $.chat.workspace.loadingFolders;
            })}
          </span>
        </div>
      )}
      {listing && (
        <ScrollArea.Root
          key={listing.path}
          className="-mx-3 border-y border-divider"
        >
          <ScrollArea.Viewport
            focusable={false}
            className="h-58 overscroll-contain py-2"
          >
            {listing.directories.length === 0 ? (
              <p className="px-2 py-2 text-sm text-muted-foreground">
                {t(($) => {
                  return $.chat.workspace.noSubfolders;
                })}
              </p>
            ) : (
              listing.directories.map((entry) => {
                return (
                  <Button
                    key={entry.path}
                    type="button"
                    variant="quiet"
                    className="w-full justify-start gap-3 px-3 text-left font-normal text-foreground"
                    onClick={() => {
                      onOpenFolder(entry.path);
                    }}
                  >
                    <Folder
                      size={14}
                      className="shrink-0 text-muted-foreground"
                    />
                    <span className="min-w-0 flex-1 truncate">
                      {entry.name}
                    </span>
                    <ChevronRight
                      size={14}
                      className="shrink-0 text-muted-foreground"
                    />
                  </Button>
                );
              })
            )}
          </ScrollArea.Viewport>
          <ScrollBar />
        </ScrollArea.Root>
      )}
      <div className="flex flex-wrap justify-end gap-2">
        <CancelFolderPicker />
        {listing && (
          <Button
            type="button"
            className="min-w-0 max-w-full"
            disabled={loading || !!error}
            onClick={() => {
              onConfirmFolder(listing.path);
            }}
          >
            <span className="truncate">
              {t(
                ($) => {
                  return $.projects.selectNamedFolder;
                },
                { name: folderBasename(listing.path) || "/" },
              )}
            </span>
          </Button>
        )}
      </div>
    </>
  );
}

function FolderBreadcrumbs({
  listing,
  loading,
  onOpenFolder,
}: {
  readonly listing: WorkspaceDirectoryListing;
  readonly loading: boolean;
  readonly onOpenFolder: (path: string) => void;
}) {
  const { t } = useTranslation();
  const { path, homePath, parentPath } = listing;
  const inHome =
    homePath !== "/" && (path === homePath || path.startsWith(homePath + "/"));
  const root = inHome ? homePath : "/";
  const parts = path.slice(root.length).split("/").filter(Boolean);
  return (
    <div
      className="order-last flex min-w-0 basis-full flex-wrap items-center text-sm sm:order-none sm:flex-1"
      title={path}
    >
      {parentPath && (
        <Button
          type="button"
          variant="quiet"
          size="icon-xs"
          disabled={loading}
          aria-label={t(($) => {
            return $.chat.workspace.upOneLevel;
          })}
          onClick={() => {
            onOpenFolder(parentPath);
          }}
        >
          <ArrowUp />
        </Button>
      )}
      {[inHome ? "~" : "/", ...parts].map((name, index) => {
        if (index === parts.length) {
          return (
            <span
              key={path}
              aria-current="location"
              className="truncate px-1 font-medium"
            >
              {name}
            </span>
          );
        }
        const ancestor =
          index === 0
            ? root
            : [inHome ? root : "", ...parts.slice(0, index)].join("/");
        return (
          <Button
            key={ancestor}
            type="button"
            variant="quiet"
            size="sm"
            className="min-w-0 max-w-full gap-1 px-1 font-normal"
            disabled={loading}
            onClick={() => {
              onOpenFolder(ancestor);
            }}
          >
            <span className="truncate">{name}</span>
            <ChevronRight />
          </Button>
        );
      })}
    </div>
  );
}

function FolderListStep({
  deviceOption,
  browse,
  onBack,
  onOpenFolder,
  onRetry,
  onOpenPathInput,
  onConfirmFolder,
}: {
  readonly deviceOption: DesktopDeviceOption;
  readonly browse: WorkspaceDirectoryBrowseState;
  readonly onBack: () => void;
  readonly onOpenFolder: (path: string | null) => void;
  readonly onRetry: () => void;
  readonly onOpenPathInput: (initialPath: string) => void;
  readonly onConfirmFolder: (path: string) => void;
}) {
  const { t } = useTranslation();
  const connectionId = deviceOption.connection.id;
  const listing = activeBrowseListing(browse, connectionId);
  const loading =
    browse.status === "loading" && browse.connectionId === connectionId;
  const error =
    browse.status === "error" && browse.connectionId === connectionId
      ? browse
      : null;
  return (
    <div className="flex min-w-0 flex-col gap-3">
      <div className="flex flex-wrap items-center gap-1">
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          aria-label={t(($) => {
            return $.chat.workspace.back;
          })}
          onClick={onBack}
        >
          <ChevronLeft size={15} />
        </Button>
        <span
          className="max-w-1/2 truncate text-sm font-medium sm:max-w-1/3"
          title={deviceOption.device.displayName}
        >
          {deviceOption.device.displayName}
        </span>
        {listing && (
          <FolderBreadcrumbs
            listing={listing}
            loading={loading}
            onOpenFolder={onOpenFolder}
          />
        )}
        {loading && listing && (
          <Loader2
            size={14}
            className="shrink-0 animate-spin text-muted-foreground"
          />
        )}
        <Button
          type="button"
          variant="quiet"
          size="sm"
          className="ml-auto px-1"
          onClick={() => {
            onOpenPathInput(listing?.path ?? "");
          }}
        >
          {t(($) => {
            return $.chat.workspace.enterPath;
          })}
        </Button>
      </div>
      <FolderListingBody
        listing={listing}
        loading={loading}
        error={error}
        onOpenFolder={onOpenFolder}
        onRetry={onRetry}
        onConfirmFolder={onConfirmFolder}
      />
    </div>
  );
}

function ManualPathStep({
  deviceName,
  pathDraft,
  onPathDraftChange,
  onBack,
  onConfirm,
}: {
  readonly deviceName: string;
  readonly pathDraft: string;
  readonly onPathDraftChange: (value: string) => void;
  readonly onBack: () => void;
  readonly onConfirm: (path: string) => void;
}) {
  const { t } = useTranslation();
  const trimmed = pathDraft.trim();
  return (
    <div className="flex min-w-0 flex-col gap-3">
      <div className="flex items-center gap-1">
        <Button
          type="button"
          variant="quiet"
          size="sm"
          aria-label={t(($) => {
            return $.chat.workspace.back;
          })}
          onClick={onBack}
        >
          <ChevronLeft size={15} />
        </Button>
        <span className="min-w-0 flex-1 truncate text-sm font-medium text-foreground">
          {deviceName}
        </span>
      </div>
      <Input
        aria-label={t(($) => {
          return $.chat.workspace.pathLabel;
        })}
        placeholder={t(($) => {
          return $.chat.workspace.pathPlaceholder;
        })}
        value={pathDraft}
        onChange={(event) => {
          onPathDraftChange(event.target.value);
        }}
        onKeyDown={(event) => {
          if (
            event.key === "Enter" &&
            trimmed &&
            !event.nativeEvent.isComposing &&
            event.nativeEvent.keyCode !== 229
          ) {
            onConfirm(trimmed);
          }
        }}
      />
      <div className="flex flex-wrap justify-end gap-2">
        <CancelFolderPicker />
        <Button
          type="button"
          disabled={!trimmed}
          onClick={() => {
            if (trimmed) {
              onConfirm(trimmed);
            }
          }}
        >
          {t(($) => {
            return $.projects.selectFolder;
          })}
        </Button>
      </div>
    </div>
  );
}

function SelectedLocalFolderCard({
  folder,
  deviceName,
  onChange,
  onClear,
}: {
  readonly folder: ProjectEditorFolder;
  readonly deviceName: string | null;
  readonly onChange: () => void;
  readonly onClear: () => void;
}) {
  const { t } = useTranslation();
  const displayPath = formatDisplayPath(folder.path, folder.homePath);
  return (
    <div className="flex min-w-0 items-start gap-1 rounded-lg border border-border px-2 py-2">
      <Folder size={15} className="mt-2 shrink-0 text-muted-foreground" />
      <div className="min-w-0 flex-1 px-1 pt-1 wrap-anywhere">
        <p className="text-sm font-medium">
          {folderBasename(folder.path) || "/"}
        </p>
        <p className="text-xs text-muted-foreground">{deviceName}</p>
        {displayPath.length > 45 ? (
          <details className="group text-xs text-muted-foreground">
            <summary className="block py-1 hover:text-foreground">
              <span className="mb-1 line-clamp-2 font-mono group-open:hidden">
                {displayPath}
              </span>
              <span className="group-open:hidden">
                {t(($) => {
                  return $.projects.showPath;
                })}
              </span>
              <span className="hidden group-open:inline">
                {t(($) => {
                  return $.projects.hidePath;
                })}
              </span>
            </summary>
            <p className="font-mono">{displayPath}</p>
          </details>
        ) : (
          <p className="font-mono text-xs text-muted-foreground">
            {displayPath}
          </p>
        )}
      </div>
      <Button
        type="button"
        variant="quiet"
        size="sm"
        aria-label={t(($) => {
          return $.projects.selectFolder;
        })}
        onClick={onChange}
      >
        <Pencil size={14} />
      </Button>
      <Button
        type="button"
        variant="quiet"
        size="sm"
        aria-label={t(($) => {
          return $.projects.clearLocalFolder;
        })}
        onClick={onClear}
      >
        <X size={14} />
      </Button>
    </div>
  );
}

function DuplicateFolderAlert({
  duplicateProject,
  onOpenExistingProject,
}: {
  readonly duplicateProject: Project;
  readonly onOpenExistingProject: (projectId: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <div
      role="alert"
      className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive"
    >
      <span className="min-w-0 flex-1 wrap-anywhere">
        {t(
          ($) => {
            return $.projects.folderAlreadyLinked;
          },
          { name: duplicateProject.name },
        )}
      </span>
      <Button
        type="button"
        variant="outline"
        size="sm"
        onClick={() => {
          onOpenExistingProject(duplicateProject.id);
        }}
      >
        {t(($) => {
          return $.projects.openExistingProject;
        })}
      </Button>
    </div>
  );
}

function useDeviceOptions() {
  const devices = useLastResolved(remoteDeviceDirectory$);
  return desktopDeviceOptions(devices ?? []);
}

export function ProjectFolderPicker() {
  const options = useDeviceOptions();
  const mountRemoteDirectory = useSet(mountRemoteDeviceDirectory$);
  const selectedId = useGet(projectEditorFolderBrowser.selectedConnectionId$);
  const projectName = useGet(projectEditorName$);
  const setProjectName = useSet(setProjectEditorName$);
  const setFolder = useSet(setProjectEditorFolder$);
  const reset = useSet(projectEditorFolderBrowser.reset$);
  function onConfirm(next: ProjectEditorFolder) {
    setFolder(next);
    if (!projectName.trim()) {
      setProjectName(folderBasename(next.path).slice(0, 120));
    }
    reset();
  }
  return (
    <div ref={mountRemoteDirectory} className="grid min-w-0 grid-cols-1 gap-3">
      <ActiveFolderPickerStep
        options={options}
        selectedDeviceOption={options.find((item) => {
          return item.connection.id === selectedId;
        })}
        onConfirm={onConfirm}
      />
    </div>
  );
}

function ActiveFolderPickerStep({
  options,
  selectedDeviceOption,
  onConfirm,
}: {
  readonly options: readonly DesktopDeviceOption[];
  readonly selectedDeviceOption: DesktopDeviceOption | undefined;
  readonly onConfirm: (next: ProjectEditorFolder) => void;
}) {
  const step = useGet(projectEditorFolderBrowser.step$);
  const pathDraft = useGet(projectEditorFolderBrowser.pathDraft$);
  const browse = useGet(projectEditorFolderBrowser.browse$);
  const setStep = useSet(projectEditorFolderBrowser.setStep$);
  const selectDevice = useSet(projectEditorFolderBrowser.selectDevice$);
  const browseDirectory = useSet(projectEditorFolderBrowser.browseDirectory$);
  const openPathInput = useSet(projectEditorFolderBrowser.openPathInput$);
  const setPathDraft = useSet(projectEditorFolderBrowser.setPathDraft$);
  const signal = useGet(pageSignal$);

  if (!selectedDeviceOption || step === "devices") {
    return (
      <DeviceListStep
        options={options}
        onSelectDevice={(option) => {
          detach(
            selectDevice(option.connection.id, null, signal),
            Reason.DomCallback,
          );
        }}
      />
    );
  }
  const connectionId = selectedDeviceOption.connection.id;
  function confirmPath(path: string) {
    onConfirm({
      connectionId,
      path,
      homePath: activeBrowseListing(browse, connectionId)?.homePath,
    });
  }
  if (step === "folders") {
    return (
      <FolderListStep
        deviceOption={selectedDeviceOption}
        browse={browse}
        onBack={() => {
          setStep("devices");
        }}
        onOpenFolder={(nextPath) => {
          detach(
            browseDirectory(
              selectedDeviceOption.connection.id,
              nextPath,
              signal,
            ),
            Reason.DomCallback,
          );
        }}
        onRetry={() => {
          const retryPath =
            browse.status === "error" ? browse.requestedPath : null;
          detach(
            browseDirectory(
              selectedDeviceOption.connection.id,
              retryPath,
              signal,
            ),
            Reason.DomCallback,
          );
        }}
        onOpenPathInput={openPathInput}
        onConfirmFolder={confirmPath}
      />
    );
  }
  if (step === "path") {
    return (
      <ManualPathStep
        deviceName={selectedDeviceOption.device.displayName}
        pathDraft={pathDraft}
        onPathDraftChange={setPathDraft}
        onBack={() => {
          setStep("folders");
        }}
        onConfirm={confirmPath}
      />
    );
  }
  return null;
}

export function ProjectLocalFolderSection({
  duplicateProject,
  onOpenExistingProject,
}: {
  readonly duplicateProject: Project | null;
  readonly onOpenExistingProject: (projectId: string) => void;
}) {
  const { t } = useTranslation();
  const options = useDeviceOptions();
  const mountRemoteDirectory = useSet(mountRemoteDeviceDirectory$);
  const folder = useGet(projectEditorFolder$);
  const setFolder = useSet(setProjectEditorFolder$);
  const setStep = useSet(projectEditorFolderBrowser.setStep$);
  const selectDevice = useSet(projectEditorFolderBrowser.selectDevice$);
  const signal = useGet(pageSignal$);
  const boundDevice = options.find((item) => {
    return item.connection.id === folder?.connectionId;
  });
  return (
    <div ref={mountRemoteDirectory} className="flex min-w-0 flex-col gap-2">
      {folder ? (
        <SelectedLocalFolderCard
          folder={folder}
          deviceName={boundDevice?.device.displayName ?? null}
          onChange={() => {
            if (!boundDevice) {
              setStep("devices");
              return;
            }
            detach(
              selectDevice(folder.connectionId, folder.path, signal),
              Reason.DomCallback,
            );
          }}
          onClear={() => {
            setFolder(null);
          }}
        />
      ) : (
        <Button
          type="button"
          variant="outline"
          className="w-full justify-start gap-2 whitespace-normal text-foreground"
          onClick={() => {
            setStep("devices");
          }}
        >
          <Folder size={15} className="text-muted-foreground" />
          {t(($) => {
            return $.projects.localFolder;
          })}
        </Button>
      )}
      {duplicateProject && (
        <DuplicateFolderAlert
          duplicateProject={duplicateProject}
          onOpenExistingProject={onOpenExistingProject}
        />
      )}
    </div>
  );
}
