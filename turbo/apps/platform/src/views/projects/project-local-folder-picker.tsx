import { useDeviceHost } from "../okou-page/remote-device-directory.tsx";
import { ComputerIdentity } from "../okou-page/computer-identity.tsx";
import { computers$ } from "../../signals/computer-signals.ts";
import {
  folderBasename,
  formatDisplayPath,
} from "../../signals/projects/project-path.ts";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowUp,
  ChevronLeft,
  ChevronRight,
  CornerDownLeft,
  Folder,
  Loader2,
  Pencil,
  X,
} from "lucide-react";
import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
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
  confirmProjectEditorFolder$,
  projectEditorFolder$,
  projectEditorFolderBrowser,
  setProjectEditorFolder$,
  type ProjectEditorFolder,
} from "../../signals/projects/project-ui.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  mountRemoteHostStatus$,
  mountRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

interface DesktopDeviceOption {
  readonly device: RemoteDirectoryDevice;
  readonly connection: RemoteDeviceConnection;
}

function desktopDeviceOptions(
  devices: readonly RemoteDirectoryDevice[],
): readonly DesktopDeviceOption[] {
  const options: DesktopDeviceOption[] = [];
  for (const device of devices) {
    const connection = device.connections[0];
    if (!connection || connection.kind === "android") {
      continue;
    }
    options.push({
      device,
      connection,
    });
  }
  return options;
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
  const { connection } = option;
  const offline = useDeviceHost(connection)?.status === "offline";
  const computer = useLastResolved(computers$)?.get(connection.id);
  return (
    <CommandItem
      value={option}
      disabled={offline}
      className={cn(MENU_ROW_HEIGHT_CLASS, "gap-2 px-3")}
      onClick={onSelect}
    >
      {computer && (
        <ComputerIdentity computer={computer} className="flex-1 min-w-0" />
      )}
      <span className="text-xs text-muted-foreground">
        {t(($) => {
          return offline ? $.remoteDevices.offline : $.projects.selectFolder;
        })}
      </span>
      <ChevronRight size={14} />
    </CommandItem>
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
  const monitor = useSet(mountRemoteHostStatus$);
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
        ref={monitor}
        className="-mx-3 flex h-68 flex-col border-t border-divider pt-2"
      >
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
              return (
                <FolderNode
                  key={option.connection.id}
                  option={option}
                  onSelect={() => {
                    onSelectDevice(option);
                  }}
                />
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
  readonly pathEditing: boolean;
  readonly pathDraft: string;
  readonly onOpenFolder: (path: string | null) => void;
  readonly onRetry: () => void;
  readonly onConfirmFolder: (path: string) => void;
}

function FolderListingBody({
  listing,
  loading,
  error,
  pathEditing,
  pathDraft,
  onOpenFolder,
  onRetry,
  onConfirmFolder,
}: FolderListingBodyProps) {
  const { t } = useTranslation();
  const trimmedDraft = pathDraft.trim();
  const confirmTarget = pathEditing ? trimmedDraft : (listing?.path ?? "");
  const showConfirmButton = pathEditing || !!listing;
  const confirmDisabled = pathEditing
    ? !trimmedDraft || loading
    : loading || !!error;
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
        {showConfirmButton && (
          <Button
            type="button"
            className="min-w-0 max-w-full"
            disabled={confirmDisabled}
            onClick={() => {
              if (confirmTarget) {
                onConfirmFolder(confirmTarget);
              }
            }}
          >
            <span className="truncate">
              {confirmTarget
                ? t(
                    ($) => {
                      return $.projects.selectNamedFolder;
                    },
                    { name: folderBasename(confirmTarget) || "/" },
                  )
                : t(($) => {
                    return $.projects.selectFolder;
                  })}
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
  const { path, homePath } = listing;
  const inHome =
    homePath !== "/" && (path === homePath || path.startsWith(homePath + "/"));
  const root = inHome ? homePath : "/";
  const parts = path.slice(root.length).split("/").filter(Boolean);
  return (
    <div className="flex min-w-0 flex-1 flex-wrap items-center text-sm">
      {[inHome ? "~" : "/", ...parts].map((name, index) => {
        if (index === parts.length) {
          return (
            <span
              key={path}
              aria-current="location"
              className="truncate px-1.5 font-medium text-foreground"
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
            size="xs"
            className="min-w-0 max-w-full gap-1 px-1.5 font-normal [&_svg]:size-3.5"
            disabled={loading}
            onClick={() => {
              onOpenFolder(ancestor);
            }}
          >
            <span className="truncate">{name}</span>
            <ChevronRight className="text-muted-foreground" />
          </Button>
        );
      })}
    </div>
  );
}

function FolderPathInput({
  loading,
  confirmDirectly,
  pathDraft,
  onCancelPathEdit,
  onPathDraftChange,
  onSubmitPathEdit,
  onConfirmFolder,
}: {
  readonly loading: boolean;
  readonly confirmDirectly: boolean;
  readonly pathDraft: string;
  readonly onCancelPathEdit: () => void;
  readonly onPathDraftChange: (value: string) => void;
  readonly onSubmitPathEdit: (path: string) => void;
  readonly onConfirmFolder: (path: string) => void;
}) {
  const { t } = useTranslation();
  const trimmed = pathDraft.trim();

  function submitDraft() {
    if (!trimmed) {
      return;
    }
    if (confirmDirectly) {
      onConfirmFolder(trimmed);
    } else {
      onSubmitPathEdit(trimmed);
    }
  }

  return (
    <div className="relative flex min-w-0 items-center">
      <Input
        autoFocus
        aria-label={t(($) => {
          return $.chat.workspace.pathLabel;
        })}
        placeholder={t(($) => {
          return $.chat.workspace.pathPlaceholder;
        })}
        className="pr-9 font-mono text-xs"
        value={pathDraft}
        disabled={loading}
        onFocus={(event) => {
          event.currentTarget.select();
        }}
        onChange={(event) => {
          onPathDraftChange(event.target.value);
        }}
        onKeyDown={(event) => {
          if (event.key === "Escape") {
            event.preventDefault();
            event.stopPropagation();
            onCancelPathEdit();
            return;
          }
          if (
            event.key === "Enter" &&
            trimmed &&
            !event.nativeEvent.isComposing &&
            event.nativeEvent.keyCode !== 229
          ) {
            event.preventDefault();
            submitDraft();
          }
        }}
      />
      <Button
        type="button"
        variant="quiet"
        size="icon-xs"
        className="absolute right-1 [&_svg]:size-3.5"
        disabled={!trimmed || loading}
        aria-label={t(($) => {
          return $.chat.workspace.enterPath;
        })}
        onClick={submitDraft}
      >
        <CornerDownLeft />
      </Button>
    </div>
  );
}

function FolderAddressBar({
  listing,
  loading,
  error,
  pathEditing,
  pathDraft,
  onOpenFolder,
  onStartPathEdit,
  onCancelPathEdit,
  onPathDraftChange,
  onSubmitPathEdit,
  onConfirmFolder,
}: {
  readonly listing: WorkspaceDirectoryListing | null;
  readonly loading: boolean;
  readonly error: Extract<
    WorkspaceDirectoryBrowseState,
    { status: "error" }
  > | null;
  readonly pathEditing: boolean;
  readonly pathDraft: string;
  readonly onOpenFolder: (path: string) => void;
  readonly onStartPathEdit: (initialPath: string) => void;
  readonly onCancelPathEdit: () => void;
  readonly onPathDraftChange: (value: string) => void;
  readonly onSubmitPathEdit: (path: string) => void;
  readonly onConfirmFolder: (path: string) => void;
}) {
  const { t } = useTranslation();
  const parentPath = listing?.parentPath;

  if (pathEditing) {
    return (
      <FolderPathInput
        loading={loading}
        confirmDirectly={
          error?.code === "offline" || error?.code === "unsupported"
        }
        pathDraft={pathDraft}
        onCancelPathEdit={onCancelPathEdit}
        onPathDraftChange={onPathDraftChange}
        onSubmitPathEdit={onSubmitPathEdit}
        onConfirmFolder={onConfirmFolder}
      />
    );
  }

  return (
    <div
      className="flex min-h-9 min-w-0 cursor-text items-center gap-0.5 rounded-lg border border-border bg-gray-50 p-1"
      title={listing?.path}
      onClick={(event) => {
        if (event.target instanceof Element && event.target.closest("button")) {
          return;
        }
        onStartPathEdit(listing?.path ?? "");
      }}
    >
      {parentPath && (
        <Button
          type="button"
          variant="quiet"
          size="icon-xs"
          className="shrink-0 [&_svg]:size-3.5"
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
      {listing ? (
        <FolderBreadcrumbs
          listing={listing}
          loading={loading}
          onOpenFolder={onOpenFolder}
        />
      ) : (
        <span className="min-w-0 flex-1 truncate px-2 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.workspace.pathPlaceholder;
          })}
        </span>
      )}
      <Button
        type="button"
        variant="quiet"
        size="icon-xs"
        showTooltip
        className="shrink-0 [&_svg]:size-3.5"
        aria-label={t(($) => {
          return $.chat.workspace.enterPath;
        })}
        onClick={() => {
          onStartPathEdit(listing?.path ?? "");
        }}
      >
        <Pencil />
      </Button>
    </div>
  );
}

function FolderListStep({
  deviceOption,
  browse,
  pathEditing,
  pathDraft,
  onBack,
  onOpenFolder,
  onRetry,
  onStartPathEdit,
  onCancelPathEdit,
  onPathDraftChange,
  onSubmitPathEdit,
  onConfirmFolder,
}: {
  readonly deviceOption: DesktopDeviceOption;
  readonly browse: WorkspaceDirectoryBrowseState;
  readonly pathEditing: boolean;
  readonly pathDraft: string;
  readonly onBack: () => void;
  readonly onOpenFolder: (path: string | null) => void;
  readonly onRetry: () => void;
  readonly onStartPathEdit: (initialPath: string) => void;
  readonly onCancelPathEdit: () => void;
  readonly onPathDraftChange: (value: string) => void;
  readonly onSubmitPathEdit: (path: string) => void;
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
      <div className="flex min-w-0 flex-col gap-2">
        <div className="flex min-w-0 items-center gap-1">
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            className="-ml-2 shrink-0"
            aria-label={t(($) => {
              return $.chat.workspace.back;
            })}
            onClick={onBack}
          >
            <ChevronLeft size={15} />
          </Button>
          <span
            className="min-w-0 flex-1 truncate text-sm font-medium text-foreground"
            title={deviceOption.device.displayName}
          >
            {deviceOption.device.displayName}
          </span>
          {loading && listing && (
            <Loader2
              size={14}
              className="shrink-0 animate-spin text-muted-foreground"
            />
          )}
        </div>
        <FolderAddressBar
          listing={listing}
          loading={loading}
          error={error}
          pathEditing={pathEditing}
          pathDraft={pathDraft}
          onOpenFolder={onOpenFolder}
          onStartPathEdit={onStartPathEdit}
          onCancelPathEdit={onCancelPathEdit}
          onPathDraftChange={onPathDraftChange}
          onSubmitPathEdit={onSubmitPathEdit}
          onConfirmFolder={onConfirmFolder}
        />
      </div>
      <FolderListingBody
        listing={listing}
        loading={loading}
        error={error}
        pathEditing={pathEditing}
        pathDraft={pathDraft}
        onOpenFolder={onOpenFolder}
        onRetry={onRetry}
        onConfirmFolder={onConfirmFolder}
      />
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

function useDeviceOptions() {
  const devices = useLastResolved(remoteDeviceDirectory$);
  return desktopDeviceOptions(devices ?? []);
}

export function ProjectFolderPicker() {
  const options = useDeviceOptions();
  const mountRemoteDirectory = useSet(mountRemoteDeviceDirectory$);
  const selectedId = useGet(projectEditorFolderBrowser.selectedConnectionId$);
  const confirmFolder = useSet(confirmProjectEditorFolder$);
  return (
    <div ref={mountRemoteDirectory} className="grid min-w-0 grid-cols-1 gap-3">
      <ActiveFolderPickerStep
        options={options}
        selectedDeviceOption={options.find((item) => {
          return item.connection.id === selectedId;
        })}
        onConfirm={confirmFolder}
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
  const pathEditing = useGet(projectEditorFolderBrowser.pathEditing$);
  const pathDraft = useGet(projectEditorFolderBrowser.pathDraft$);
  const browse = useGet(projectEditorFolderBrowser.browse$);
  const setStep = useSet(projectEditorFolderBrowser.setStep$);
  const selectDevice = useSet(projectEditorFolderBrowser.selectDevice$);
  const browseDirectory = useSet(projectEditorFolderBrowser.browseDirectory$);
  const startPathEdit = useSet(projectEditorFolderBrowser.startPathEdit$);
  const cancelPathEdit = useSet(projectEditorFolderBrowser.cancelPathEdit$);
  const setPathDraft = useSet(projectEditorFolderBrowser.setPathDraft$);
  const submitPathEdit = useSet(projectEditorFolderBrowser.submitPathEdit$);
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
        pathEditing={pathEditing}
        pathDraft={pathDraft}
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
        onStartPathEdit={startPathEdit}
        onCancelPathEdit={cancelPathEdit}
        onPathDraftChange={setPathDraft}
        onSubmitPathEdit={(nextPath) => {
          detach(
            submitPathEdit(
              selectedDeviceOption.connection.id,
              nextPath,
              signal,
            ),
            Reason.DomCallback,
          );
        }}
        onConfirmFolder={confirmPath}
      />
    );
  }
  return null;
}

export function ProjectLocalFolderSection() {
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
    </div>
  );
}
