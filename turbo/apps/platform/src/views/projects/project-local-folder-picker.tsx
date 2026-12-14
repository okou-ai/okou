import { nodeSidebarEnabled$ } from "../../signals/remote-node.ts";
import { now } from "../../lib/time.ts";
import {
  DeviceIdentity,
  useDeviceHost,
  useDeviceExpiry,
} from "../okou-page/remote-device-directory.tsx";
import { ServiceDialogContent } from "../okou-page/remote-service-permissions.tsx";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowUp,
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
import { Button, Input, Dialog, DialogTrigger } from "@okouai/ui";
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
    <Button
      type="button"
      variant="quiet"
      disabled={offline}
      className="w-full h-auto py-2 gap-2 text-left text-foreground"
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
    </Button>
  );
  return (
    <Dialog>
      {needsGrant ? <DialogTrigger render={button} /> : button}
      <ServiceDialogContent
        device={device}
        selectFolder={offline ? undefined : onSelect}
      />
    </Dialog>
  );
}

function FolderNodes({
  options,
  onSelectDevice,
}: {
  readonly options: readonly DesktopDeviceOption[];
  readonly onSelectDevice: (option: DesktopDeviceOption) => void;
}) {
  const { t } = useTranslation();
  const monitor = useSet(mountRemoteHostStatus$);
  const query = useGet(projectEditorFolderBrowser.search$);
  const change = useSet(projectEditorFolderBrowser.setSearch$);
  const match = options.filter((item) => {
    return item.device.displayName
      .toLocaleLowerCase()
      .includes(query.trim().toLocaleLowerCase());
  });
  const expiry = useDeviceExpiry(
    options.map((item) => {
      return item.device;
    }),
  );
  const label = t(($) => {
    return $.remoteDevices.find;
  });
  return (
    <div ref={monitor} className="grid min-w-0 gap-2">
      {expiry}
      <Input
        type="search"
        value={query}
        aria-label={label}
        placeholder={label}
        onChange={(event) => {
          change(event.currentTarget.value);
        }}
      />
      <div className="max-h-64 overflow-y-auto divide-y divide-divider">
        {match.map((option) => {
          return (
            <FolderNode
              key={option.connection.id}
              option={option}
              onSelect={() => {
                onSelectDevice(option);
              }}
            />
          );
        })}
        {!match.length && (
          <p className="p-2 text-sm text-muted-foreground">
            {t(($) => {
              return $.remoteDevices.noMatches;
            })}
          </p>
        )}
      </div>
      <div className="flex justify-end">
        <CancelFolderPicker />
      </div>
    </div>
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
  if (sidebar && options.length) {
    return <FolderNodes options={options} onSelectDevice={onSelectDevice} />;
  }
  return (
    <>
      {options.length === 0 ? (
        <p className="px-1 py-2 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.workspace.noComputers;
          })}
        </p>
      ) : (
        <div className="flex max-h-48 flex-col gap-0.5 overflow-y-auto">
          {options.map((option) => {
            return (
              <Button
                key={option.connection.id}
                type="button"
                variant="quiet"
                className="w-full justify-start gap-2 text-left text-foreground"
                onClick={() => {
                  onSelectDevice(option);
                }}
              >
                <Laptop size={15} className="shrink-0 text-muted-foreground" />
                <span className="min-w-0 flex-1 truncate">
                  {option.device.displayName}
                </span>
                <ChevronRight
                  size={14}
                  className="shrink-0 text-muted-foreground"
                />
              </Button>
            );
          })}
        </div>
      )}
      <div className="flex justify-end">
        <CancelFolderPicker />
      </div>
    </>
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
  const canGoUp = listing !== null && listing.path !== "/";
  return (
    <>
      {listing && (
        <div className="flex items-center gap-2 border-t border-border pt-3">
          <Button
            type="button"
            variant="quiet"
            size="sm"
            disabled={!canGoUp || loading}
            aria-label={t(($) => {
              return $.chat.workspace.upOneLevel;
            })}
            onClick={() => {
              onOpenFolder(folderParent(listing.path));
            }}
          >
            <ArrowUp size={14} />
          </Button>
          <div className="min-w-0 flex-1 wrap-anywhere">
            <p className="text-sm font-medium">
              {folderBasename(listing.path) || "/"}
            </p>
            <p
              className="font-mono text-xs text-muted-foreground"
              title={listing.path}
            >
              {formatDisplayPath(listing.path, listing.homePath)}
            </p>
          </div>
          {loading && (
            <Loader2
              size={14}
              className="shrink-0 animate-spin text-muted-foreground"
            />
          )}
        </div>
      )}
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
        <div className="flex max-h-44 flex-col gap-0.5 overflow-y-auto">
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
                  className="w-full justify-start gap-2 text-left text-foreground"
                  onClick={() => {
                    onOpenFolder(entry.path);
                  }}
                >
                  <Folder
                    size={14}
                    className="shrink-0 text-muted-foreground"
                  />
                  <span className="min-w-0 flex-1 truncate">{entry.name}</span>
                  <ChevronRight
                    size={14}
                    className="shrink-0 text-muted-foreground"
                  />
                </Button>
              );
            })
          )}
        </div>
      )}
      <div className="flex flex-wrap justify-end gap-2 pt-2">
        <CancelFolderPicker />
        {listing && (
          <Button
            type="button"
            disabled={loading || !!error}
            onClick={() => {
              onConfirmFolder(listing.path);
            }}
          >
            {t(($) => {
              return $.projects.selectFolder;
            })}
          </Button>
        )}
      </div>
    </>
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
          {deviceOption.device.displayName}
        </span>
        <Button
          type="button"
          variant="quiet"
          size="sm"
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
  return (
    <div className="flex min-w-0 items-start gap-1 rounded-lg border border-border px-2 py-2">
      <Folder size={15} className="mt-2 shrink-0 text-muted-foreground" />
      <div className="min-w-0 flex-1 px-1 pt-1 wrap-anywhere">
        <p className="text-sm font-medium">
          {folderBasename(folder.path) || "/"}
        </p>
        <p className="text-xs text-muted-foreground">{deviceName}</p>
        {folder.path.length > 45 ? (
          <details className="group text-xs text-muted-foreground">
            <summary className="block py-1 hover:text-foreground">
              <span className="mb-1 line-clamp-2 font-mono group-open:hidden">
                {folder.path}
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
            <p className="font-mono">{folder.path}</p>
          </details>
        ) : (
          <p className="font-mono text-xs text-muted-foreground">
            {folder.path}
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
        onConfirmFolder={(selectedPath) => {
          onConfirm({
            connectionId: selectedDeviceOption.connection.id,
            path: selectedPath,
          });
        }}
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
        onConfirm={(selectedPath) => {
          onConfirm({
            connectionId: selectedDeviceOption.connection.id,
            path: selectedPath,
          });
        }}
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
