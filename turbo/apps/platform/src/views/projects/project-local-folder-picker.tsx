import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowUp,
  ChevronLeft,
  ChevronRight,
  Folder,
  Laptop,
  Loader2,
  Terminal,
  X,
} from "lucide-react";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import type {
  RemoteDeviceConnection,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { Button, Input, cn } from "@okouai/ui";
import { now } from "../../lib/time.ts";
import {
  localFolderProjectEnabled$,
  type WorkspaceDirectoryBrowseErrorCode,
  type WorkspaceDirectoryBrowseState,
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
  composerRemoteDeviceClock$,
  deviceAccessAllowed,
  mountRemoteDeviceDirectory$,
  remoteDeviceAccessPending$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

type DeviceAccessStatus = "allowed" | "needs-access";

interface DesktopDeviceOption {
  readonly device: RemoteDeviceDirectoryItem;
  readonly connection: RemoteDeviceConnection;
  readonly status: DeviceAccessStatus;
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
    options.push({
      device,
      connection,
      status: deviceAccessAllowed(device, time) ? "allowed" : "needs-access",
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

function StatusDot({ status }: { readonly status: DeviceAccessStatus }) {
  return (
    <span
      className={cn(
        "inline-block size-1.5 shrink-0 rounded-full",
        status === "allowed" ? "bg-emerald-600" : "bg-amber-500",
      )}
      aria-hidden
    />
  );
}

function BrowseErrorText({
  code,
}: {
  readonly code: WorkspaceDirectoryBrowseErrorCode;
}) {
  const { t } = useTranslation();
  if (code === "access-required") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.allowAccessPrompt;
        })}
      </>
    );
  }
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

function DeviceListStep({
  options,
  onSelectDevice,
  onCancel,
}: {
  readonly options: readonly DesktopDeviceOption[];
  readonly onSelectDevice: (option: DesktopDeviceOption) => void;
  readonly onCancel: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col gap-1.5 rounded-lg border border-border p-2">
      <div className="flex items-center justify-between gap-2 px-1">
        <span className="text-xs font-medium text-muted-foreground">
          {t(($) => {
            return $.chat.workspace.chooseComputer;
          })}
        </span>
        <Button type="button" variant="quiet" size="sm" onClick={onCancel}>
          {t(($) => {
            return $.projects.close;
          })}
        </Button>
      </div>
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
                <StatusDot status={option.status} />
                <ChevronRight
                  size={14}
                  className="shrink-0 text-muted-foreground"
                />
              </Button>
            );
          })}
        </div>
      )}
    </div>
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
        <div className="flex items-center gap-1 rounded-md bg-muted/50 px-2 py-1">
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
          <span
            className="min-w-0 flex-1 truncate font-mono text-xs text-muted-foreground"
            title={listing.path}
          >
            {formatDisplayPath(listing.path, listing.homePath)}
          </span>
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
        <>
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
          </div>
          <div className="flex justify-end border-t border-border pt-2">
            <Button
              type="button"
              size="sm"
              onClick={() => {
                onConfirmFolder(listing.path);
              }}
            >
              {t(($) => {
                return $.chat.workspace.useThisFolder;
              })}
            </Button>
          </div>
        </>
      )}
    </>
  );
}

function FolderListStep({
  deviceOption,
  browse,
  accessPending,
  onBack,
  onOpenFolder,
  onAllowAccess,
  onRetry,
  onOpenPathInput,
  onConfirmFolder,
}: {
  readonly deviceOption: DesktopDeviceOption;
  readonly browse: WorkspaceDirectoryBrowseState;
  readonly accessPending: boolean;
  readonly onBack: () => void;
  readonly onOpenFolder: (path: string | null) => void;
  readonly onAllowAccess: () => void;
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
  const needsAccess =
    deviceOption.status === "needs-access" || error?.code === "access-required";
  return (
    <div className="flex flex-col gap-2 rounded-lg border border-border p-2">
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
          aria-label={t(($) => {
            return $.chat.workspace.enterPath;
          })}
          onClick={() => {
            onOpenPathInput(listing?.path ?? "");
          }}
        >
          <Terminal size={14} />
        </Button>
      </div>
      {needsAccess ? (
        <div className="flex flex-col gap-2 px-1 py-2">
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.chat.workspace.allowAccessPrompt;
            })}
          </p>
          <div className="flex items-center gap-2">
            <Button
              type="button"
              size="sm"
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
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => {
                onOpenPathInput("");
              }}
            >
              {t(($) => {
                return $.chat.workspace.enterPath;
              })}
            </Button>
          </div>
        </div>
      ) : (
        <FolderListingBody
          listing={listing}
          loading={loading}
          error={error}
          onOpenFolder={onOpenFolder}
          onRetry={onRetry}
          onConfirmFolder={onConfirmFolder}
        />
      )}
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
    <div className="flex flex-col gap-2 rounded-lg border border-border p-2">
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
          if (event.key === "Enter" && trimmed) {
            event.preventDefault();
            onConfirm(trimmed);
          }
        }}
      />
      <div className="flex justify-end">
        <Button
          type="button"
          size="sm"
          disabled={!trimmed}
          onClick={() => {
            if (trimmed) {
              onConfirm(trimmed);
            }
          }}
        >
          {t(($) => {
            return $.chat.workspace.confirm;
          })}
        </Button>
      </div>
    </div>
  );
}

function SelectedLocalFolderCard({
  folder,
  deviceName,
  onClear,
}: {
  readonly folder: ProjectEditorFolder;
  readonly deviceName: string | null;
  readonly onClear: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex items-center gap-2 rounded-lg border border-border bg-muted/30 px-3 py-2">
      <Folder size={15} className="shrink-0 text-muted-foreground" />
      <div className="min-w-0 flex-1">
        <p className="truncate text-sm font-medium text-foreground">
          {folderBasename(folder.path)}
        </p>
        <p
          className="truncate font-mono text-xs text-muted-foreground"
          title={folder.path}
        >
          {deviceName ? `${deviceName} · ${folder.path}` : folder.path}
        </p>
      </div>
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
      className="flex items-center justify-between gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive"
    >
      <span className="min-w-0 flex-1">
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

function ActiveFolderPickerStep({
  options,
  selectedDeviceOption,
  onConfirm,
}: {
  readonly options: readonly DesktopDeviceOption[];
  readonly selectedDeviceOption: DesktopDeviceOption | null;
  readonly onConfirm: (next: ProjectEditorFolder) => void;
}) {
  const step = useGet(projectEditorFolderBrowser.step$);
  const pathDraft = useGet(projectEditorFolderBrowser.pathDraft$);
  const browse = useGet(projectEditorFolderBrowser.browse$);
  const setStep = useSet(projectEditorFolderBrowser.setStep$);
  const selectDevice = useSet(projectEditorFolderBrowser.selectDevice$);
  const browseDirectory = useSet(projectEditorFolderBrowser.browseDirectory$);
  const allowAccessAndBrowse = useSet(
    projectEditorFolderBrowser.allowAccessAndBrowse$,
  );
  const openPathInput = useSet(projectEditorFolderBrowser.openPathInput$);
  const setPathDraft = useSet(projectEditorFolderBrowser.setPathDraft$);
  const pendingAccessDevices = useGet(remoteDeviceAccessPending$);
  const signal = useGet(pageSignal$);

  if (step === "devices") {
    return (
      <DeviceListStep
        options={options}
        onSelectDevice={(option) => {
          detach(
            selectDevice(
              option.connection.id,
              null,
              option.status === "allowed",
              signal,
            ),
            Reason.DomCallback,
          );
        }}
        onCancel={() => {
          setStep("closed");
        }}
      />
    );
  }
  if (step === "folders" && selectedDeviceOption) {
    return (
      <FolderListStep
        deviceOption={selectedDeviceOption}
        browse={browse}
        accessPending={pendingAccessDevices.has(selectedDeviceOption.device.id)}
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
        onAllowAccess={() => {
          detach(
            allowAccessAndBrowse(
              selectedDeviceOption.device.id,
              selectedDeviceOption.connection.id,
              null,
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
  if (step === "path" && selectedDeviceOption) {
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
  const enabled = useLastResolved(localFolderProjectEnabled$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  useGet(composerRemoteDeviceClock$);
  const mountRemoteDirectory = useSet(mountRemoteDeviceDirectory$);
  const folder = useGet(projectEditorFolder$);
  const setFolder = useSet(setProjectEditorFolder$);
  const projectName = useGet(projectEditorName$);
  const setProjectName = useSet(setProjectEditorName$);
  const step = useGet(projectEditorFolderBrowser.step$);
  const selectedConnectionId = useGet(
    projectEditorFolderBrowser.selectedConnectionId$,
  );
  const setStep = useSet(projectEditorFolderBrowser.setStep$);

  if (!enabled) {
    return null;
  }

  const options = desktopDeviceOptions(devices ?? [], now());
  const selectedDeviceOption =
    options.find((item) => {
      return item.connection.id === selectedConnectionId;
    }) ?? null;
  const boundDevice = folder
    ? (options.find((item) => {
        return item.connection.id === folder.connectionId;
      }) ?? null)
    : null;

  function confirmSelection(next: ProjectEditorFolder) {
    setFolder(next);
    if (!projectName.trim()) {
      setProjectName(folderBasename(next.path).slice(0, 120));
    }
    setStep("closed");
  }

  return (
    <div ref={mountRemoteDirectory} className="flex flex-col gap-1.5">
      <span className="text-sm font-medium">
        {t(($) => {
          return $.projects.localFolder;
        })}
      </span>

      {step === "closed" && folder && (
        <SelectedLocalFolderCard
          folder={folder}
          deviceName={boundDevice?.device.displayName ?? null}
          onClear={() => {
            setFolder(null);
          }}
        />
      )}

      {step === "closed" && !folder && (
        <Button
          type="button"
          variant="outline"
          className="w-full justify-start gap-2 text-foreground"
          onClick={() => {
            setStep("devices");
          }}
        >
          <Laptop size={15} className="text-muted-foreground" />
          <span>
            {t(($) => {
              return $.projects.attachLocalFolder;
            })}
          </span>
        </Button>
      )}

      {step !== "closed" && (
        <ActiveFolderPickerStep
          options={options}
          selectedDeviceOption={selectedDeviceOption}
          onConfirm={confirmSelection}
        />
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
