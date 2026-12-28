import { useDeviceHost } from "../okou-page/remote-device-directory.tsx";
import { ComputerIdentity } from "../okou-page/computer-identity.tsx";
import { computers$ } from "../../signals/computer-signals.ts";
import {
  folderBasename,
  formatDisplayPath,
} from "../../signals/projects/project-path.ts";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ChevronRight, Folder, Pencil, X } from "lucide-react";
import { DesktopFolderPicker } from "../components/desktop-folder-picker.tsx";
import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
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
import {
  confirmProjectEditorFolder$,
  projectEditorFolder$,
  projectEditorFolderBrowser,
  setProjectEditorFolder$,
  type ProjectEditorFolder,
} from "../../signals/projects/project-ui.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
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
      <div className="-mx-3 flex h-68 flex-col border-t border-divider pt-2">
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
  const selectedId = useGet(projectEditorFolderBrowser.selectedConnectionId$);
  const step = useGet(projectEditorFolderBrowser.step$);
  const setStep = useSet(projectEditorFolderBrowser.setStep$);
  const selectDevice = useSet(projectEditorFolderBrowser.selectDevice$);
  const confirmFolder = useSet(confirmProjectEditorFolder$);
  const signal = useGet(pageSignal$);
  const selected = options.find((item) => {
    return item.connection.id === selectedId;
  });
  return (
    <div className="grid min-w-0 grid-cols-1 gap-3">
      {selected && step === "folders" ? (
        <DesktopFolderPicker
          browser={projectEditorFolderBrowser}
          connectionId={selected.connection.id}
          deviceMenu={{
            displayName: selected.device.displayName,
            onBack: () => {
              setStep("devices");
            },
          }}
          onConfirm={(path, homePath) => {
            confirmFolder({
              connectionId: selected.connection.id,
              path,
              homePath,
            });
          }}
        />
      ) : (
        <DeviceListStep
          options={options}
          onSelectDevice={(option) => {
            detach(
              selectDevice(option.connection.id, null, signal),
              Reason.DomCallback,
            );
          }}
        />
      )}
    </div>
  );
}

export function ProjectLocalFolderSection() {
  const { t } = useTranslation();
  const options = useDeviceOptions();
  const folder = useGet(projectEditorFolder$);
  const setFolder = useSet(setProjectEditorFolder$);
  const setStep = useSet(projectEditorFolderBrowser.setStep$);
  const selectDevice = useSet(projectEditorFolderBrowser.selectDevice$);
  const signal = useGet(pageSignal$);
  const boundDevice = options.find((item) => {
    return item.connection.id === folder?.connectionId;
  });
  return (
    <div className="flex min-w-0 flex-col gap-2">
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
