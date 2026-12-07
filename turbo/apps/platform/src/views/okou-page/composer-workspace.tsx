import type { FormEvent } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Check,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  Folder,
  FolderOpen,
  Laptop,
  Plus,
  Terminal,
  X,
} from "lucide-react";
import type { ChatThreadWorkspace } from "@okouai/api-contracts/contracts/chat-threads";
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
  type WorkspacePopoverStep,
} from "../../signals/okou-page/thread-workspace.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  composerRemoteDeviceClock$,
  deviceAccessAllowed,
  mountRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import { detach, Reason } from "../../signals/utils.ts";

const DESKTOP_ONLINE_WINDOW_MS = 90 * 1000;

type WorkspaceStatus = "online" | "needs-access" | "offline";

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
    const lastSeen = connection.lastSeenAt
      ? Date.parse(connection.lastSeenAt)
      : Number.NaN;
    const online =
      Number.isFinite(lastSeen) && time - lastSeen <= DESKTOP_ONLINE_WINDOW_MS;
    const status: WorkspaceStatus = !online
      ? "offline"
      : deviceAccessAllowed(device, time)
        ? "online"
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
    status === "online"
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

function WorkspaceFolderPicker({
  deviceName,
  connectionId,
  current,
  recent,
  onBack,
  onPickPath,
  onOpenPathInput,
}: {
  readonly deviceName: string;
  readonly connectionId: string;
  readonly current: ChatThreadWorkspace | null;
  readonly recent: readonly ChatThreadWorkspace[];
  readonly onBack: () => void;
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
      {deviceRecent.length > 0 && (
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
    return (
      <PopoverTrigger
        render={
          <Button
            type="button"
            variant="quiet"
            size="sm"
            className="h-8 shrink-0 gap-1.5 px-2.5 text-[13px] font-normal leading-5 text-muted-foreground data-popup-open:bg-state-hover data-popup-open:text-foreground"
          />
        }
      >
        <Folder size={15} aria-hidden />
        <span>
          {t(($) => {
            return $.chat.workspace.label;
          })}
        </span>
        <ChevronDown size={12} aria-hidden />
      </PopoverTrigger>
    );
  }
  const statusNote =
    boundStatus === "offline"
      ? t(($) => {
          return $.chat.workspace.offline;
        })
      : boundStatus === "needs-access"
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
              <Folder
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

function WorkspacePopoverBody({
  step,
  current,
  currentOption,
  activeOption,
  options,
  recent,
  boundStatus,
  pathDraft,
  onSetStep,
  onSelectDevice,
  onOpenPathInput,
  onPathChange,
  onApplyWorkspace,
  onConnectComputer,
}: {
  readonly step: WorkspacePopoverStep;
  readonly current: ChatThreadWorkspace | null;
  readonly currentOption: DesktopDeviceOption | null;
  readonly activeOption: DesktopDeviceOption | null;
  readonly options: readonly DesktopDeviceOption[];
  readonly recent: readonly ChatThreadWorkspace[];
  readonly boundStatus: WorkspaceStatus;
  readonly pathDraft: string;
  readonly onSetStep: (step: WorkspacePopoverStep) => void;
  readonly onSelectDevice: (connectionId: string) => void;
  readonly onOpenPathInput: (initialPath: string) => void;
  readonly onPathChange: (value: string) => void;
  readonly onApplyWorkspace: (next: ChatThreadWorkspace | null) => void;
  readonly onConnectComputer: () => void;
}) {
  if (step === "bound" && current) {
    return (
      <WorkspaceBoundMenu
        workspace={current}
        deviceName={currentOption?.device.displayName ?? null}
        status={boundStatus}
        onChangeFolder={() => {
          if (currentOption) {
            onSelectDevice(currentOption.connection.id);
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
      current?.connectionId === activeOption.connection.id ? current.path : "";
    return (
      <WorkspaceFolderPicker
        deviceName={activeOption.device.displayName}
        connectionId={activeOption.connection.id}
        current={current}
        recent={recent}
        onBack={() => {
          onSetStep("devices");
        }}
        onPickPath={(path) => {
          onApplyWorkspace({ connectionId: activeOption.connection.id, path });
        }}
        onOpenPathInput={() => {
          onOpenPathInput(initialPath);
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
      onSelectDevice={onSelectDevice}
      onConnectComputer={onConnectComputer}
    />
  );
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
  const pageSignal = useGet(pageSignal$);
  const setWorkspace = useSet(workspaceSignals.setWorkspace$);
  const setDownloadOpen = useSet(
    signals.computer.setComputerUseDownloadDialogOpen$,
  );
  const mountDirectory = useSet(mountRemoteDeviceDirectory$);
  const current = useLastResolved(workspaceSignals.workspace$) ?? null;
  const devices = useLastResolved(remoteDeviceDirectory$) ?? [];
  const recent = useLastResolved(recentWorkspaces$) ?? [];
  const open = useGet(ui.open$);
  const step = useGet(ui.step$);
  const selectedConnectionId = useGet(ui.selectedConnectionId$);
  const pathDraft = useGet(ui.pathDraft$);
  const setOpen = useSet(ui.setOpen$);
  const setStep = useSet(ui.setStep$);
  const selectDevice = useSet(ui.selectDevice$);
  const openPathInput = useSet(ui.openPathInput$);
  const setPathDraft = useSet(ui.setPathDraft$);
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
  const boundStatus: WorkspaceStatus = currentOption?.status ?? "offline";

  function applyWorkspace(next: ChatThreadWorkspace | null) {
    setOpen(false, next);
    detach(setWorkspace(next, pageSignal), Reason.DomCallback);
  }

  return (
    <span ref={mountDirectory} className="inline-flex shrink-0 items-center">
      <div className="mr-1 h-5 w-px shrink-0 bg-divider/60" aria-hidden />
      <Popover
        open={open}
        onOpenChange={(nextOpen) => {
          setOpen(nextOpen, current);
        }}
      >
        <WorkspaceTrigger
          current={current}
          open={open}
          boundStatus={boundStatus}
          deviceName={currentOption?.device.displayName ?? null}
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
            step={step}
            current={current}
            currentOption={currentOption}
            activeOption={activeOption}
            options={options}
            recent={recent}
            boundStatus={boundStatus}
            pathDraft={pathDraft}
            onSetStep={setStep}
            onSelectDevice={selectDevice}
            onOpenPathInput={openPathInput}
            onPathChange={setPathDraft}
            onApplyWorkspace={applyWorkspace}
            onConnectComputer={() => {
              setOpen(false, current);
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
