import { MacActions, MacCard, MacMenuItems } from "./this-mac.tsx";
import type { DesktopComputer } from "../../lib/desktop-chat.ts";
import { workspaceComputers$ } from "../../signals/external/feature-switch.ts";
import { RemoteGuideButton } from "./remote-guide-button.tsx";
import {
  computerRowRadius,
  computerSectionClassName,
} from "./computer-section.tsx";
import { openAuditHistory$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { openDeviceChat$ } from "../../signals/okou-page/device-chat.ts";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { ComputerVersion } from "./computer-version.tsx";
import { thisMac$, openMacViewer$ } from "../../signals/desktop-computer.ts";
import { NodeActions, getNodeCapabilities } from "./remote-node-actions.tsx";
import { remotePanel$ } from "../../signals/remote-node.ts";
import {
  ComputerPresenceBadge,
  useComputerTitle,
} from "./computer-identity.tsx";
import { computers$, noComputerHost$ } from "../../signals/computer-signals.ts";
import { RemoteSharingDialog } from "./remote-sharing.tsx";
import { editSharing$ } from "../../signals/remote-sharing.ts";
import {
  serviceSummary,
  ServicePermissionButton,
  ServicePolicyControl,
} from "./remote-service-permissions.tsx";

import { buttonVariants } from "@okouai/ui/components/ui/button";
import type { ConnectorAccountPolicyChoice } from "@okouai/api-contracts/contracts/chat-connector-access";
import type {
  RemoteAudience,
  RemoteDeviceAccess,
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  IconButton,
  Button,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogStep,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuTrigger,
  Input,
  Skeleton,
  cn,
} from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  MessageCircle,
  History,
  MoreHorizontal,
  ChevronRight,
  Laptop,
  Smartphone,
  LockKeyhole,
  LockKeyholeOpen,
  Pencil,
  User,
  Users,
  Trash2,
} from "lucide-react";
import type { FormEvent, ReactNode } from "react";
import { i18n } from "../../i18n/index.ts";
import { useTranslation } from "react-i18next";
import {
  formatLocalDateTime,
  formatRelativeTimestamp,
} from "../../i18n/format.ts";
import {
  monthDayTimeFormat$,
  relativeTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { now } from "../../lib/time.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  canOpenBrowserPanel,
  computerCatalog$,
} from "../../signals/remote-device-directory.ts";
import {
  closeDeviceDetails$,
  deviceAccessAllowed,
  inlineDeviceRenameDraft$,
  closeRemoteDeviceRename$,
  deleteRemoteDevice$,
  finishRemoteDeviceRenameClose$,
  computerAllowance$,
  invalidateRemoteDeviceDirectory$,
  mountRemoteDeviceRename$,
  mountInlineDeviceRename$,
  openRemoteDeviceRename$,
  remoteDeviceDirectory$,
  remoteDeviceRenameDraft$,
  remoteDeviceRenameRequest$,
  renameRemoteDevice$,
  renameRemoteDeviceInline$,
  selectedRemoteDeviceId$,
  updateInlineDeviceRename$,
  updateRemoteDeviceAccess$,
  remoteDeviceAccessPending$,
  updateRemoteDeviceRename$,
} from "../../signals/remote-devices.ts";
import {
  closeRemoteResource$,
  remoteResourceSearchParams,
} from "../../signals/remote-resource-detail.ts";
import { searchParams$, updateSearchParams$ } from "../../signals/route.ts";
import { detach, onDomEventFn, Reason } from "../../signals/utils.ts";
import {
  AccessPolicyDropdown,
  useAccessPolicyOptions,
} from "./components/settings/connector-account-policy-control.tsx";
import { connectorsSearch$ } from "../../signals/okou-page/settings/connectors.ts";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import { Link } from "../router/link.tsx";
import { shouldHandleLinkClick } from "../router/link-click.ts";

export const directoryParams = Object.freeze({ scope: "remote-control" });

export function deviceLink(deviceId?: string) {
  const searchParams = new URLSearchParams(directoryParams);
  if (deviceId) {
    searchParams.set("remoteDevice", deviceId);
  }
  return { searchParams };
}

export function connectionLabel(kind: RemoteDeviceConnectionKind) {
  return i18n.t(($) => {
    return kind === "android"
      ? $.remoteDevices.androidPhone
      : $.remoteControlSetup.computerUse;
  });
}

function matchesConnection(connection: RemoteDeviceConnection, term: string) {
  return [
    connection.displayName,
    connection.kind,
    connectionLabel(connection.kind),
  ].some((text) => {
    return text.toLocaleLowerCase().includes(term);
  });
}
export function matchesRemoteDevice(
  device: Pick<RemoteDirectoryDevice, "displayName" | "connections">,
  term: string,
) {
  return (
    device.displayName.toLocaleLowerCase().includes(term) ||
    device.connections.some((connection) => {
      return matchesConnection(connection, term);
    })
  );
}

const devicePolicies: Record<ConnectorAccountPolicyChoice, RemoteDeviceAccess> =
  Object.freeze({
    "allow-always": { mode: "always" },
    "allow-1h": { mode: "for", hours: 1 },
    "allow-24h": { mode: "for", hours: 24 },
    "allow-7d": { mode: "for", hours: 168 },
    deny: { mode: "denied" },
  });

function remoteDeviceAccessUntilText(expiresAt: string): string {
  return i18n.t(
    ($) => {
      return $.remoteDevices.accessUntil;
    },
    {
      time: formatLocalDateTime(expiresAt),
    },
  );
}

function useDevicePolicy(device: RemoteDirectoryDevice) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const [saving, save] = useLoadableSet(updateRemoteDeviceAccess$);
  const pending = useGet(remoteDeviceAccessPending$).has(device.id);
  return {
    pending,
    error:
      saving.state === "hasError"
        ? t(($) => {
            return $.remoteDevices.saveFailed;
          })
        : undefined,
    onChange(choice: ConnectorAccountPolicyChoice) {
      detach(
        save(device.id, devicePolicies[choice], signal),
        Reason.DomCallback,
      );
    },
  };
}

export function RemoteDevicePolicyControl({
  device,
  enabled,
  fullWidth = false,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly enabled: boolean;
  readonly fullWidth?: boolean;
}) {
  const { t } = useTranslation();
  const policy = useDevicePolicy(device);
  if (device.services) {
    return <ServicePolicyControl device={device} fullWidth={fullWidth} />;
  }
  return (
    <AccessPolicyDropdown
      policy={{ enabled, expiresAt: enabled ? device.accessExpiresAt : null }}
      accessLabel={t(
        ($) => {
          return $.connectorChatAccess.accountAccess;
        },
        {
          account: device.displayName,
        },
      )}
      {...policy}
      fullWidth={fullWidth}
      formatExpiry={remoteDeviceAccessUntilText}
    />
  );
}

export function RemoteDeviceLoadError() {
  const { t } = useTranslation();
  const retry = useSet(invalidateRemoteDeviceDirectory$);
  return (
    <div
      role="alert"
      className="flex items-center justify-between gap-3 py-2 text-sm"
    >
      <span>
        {t(($) => {
          return $.remoteDevices.loadFailed;
        })}
      </span>
      <Button size="sm" variant="outline" onClick={retry}>
        {t(($) => {
          return $.remoteDevices.retry;
        })}
      </Button>
    </div>
  );
}

const deviceNameLimit = 120;

function RemoteDeviceNameField({
  name,
  onChange,
  readOnly,
}: {
  readonly name: string;
  readonly onChange: (name: string) => void;
  readonly readOnly?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <label className="grid gap-2 text-sm font-medium">
      {t(($) => {
        return $.remoteDevices.name;
      })}
      <Input
        value={name}
        onChange={(event) => {
          onChange(event.target.value);
        }}
        onKeyDown={(event) => {
          if (
            event.key === "Enter" &&
            (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229)
          ) {
            event.preventDefault();
          }
        }}
        readOnly={readOnly}
        required
        maxLength={deviceNameLimit}
      />
    </label>
  );
}

function RemoteDeviceConnectionRow({
  connection,
}: {
  readonly connection: RemoteDeviceConnection;
}) {
  const { t } = useTranslation();
  const params = useGet(searchParams$);
  const navigate = useSet(updateSearchParams$);
  const relativeTimeFormat = useGet(relativeTimeFormat$);
  const monthDayTimeFormat = useGet(monthDayTimeFormat$);
  const details = remoteResourceSearchParams(
    params,
    connection.kind,
    connection.id,
  );
  const kind = connectionLabel(connection.kind);
  const content = (
    <>
      <span className="grid size-8 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50">
        {connection.kind === "android" ? (
          <Smartphone size={16} aria-hidden />
        ) : (
          <Laptop size={16} aria-hidden />
        )}
      </span>
      <span className="min-w-0 flex-1">
        <span className="block truncate text-sm font-medium">
          {connection.displayName}
        </span>
        <span className="text-xs text-muted-foreground">
          {kind}
          {connection.lastSeenAt && (
            <>
              {" "}
              ·{" "}
              {t(
                ($) => {
                  return $.remoteDevices.lastSeen;
                },
                {
                  time: formatRelativeTimestamp(
                    connection.lastSeenAt,
                    relativeTimeFormat,
                    monthDayTimeFormat,
                  ),
                },
              )}
            </>
          )}
        </span>
      </span>
      <ChevronRight
        size={14}
        aria-hidden
        className="shrink-0 text-muted-foreground"
      />
    </>
  );
  const rowClass =
    "flex min-w-0 flex-1 items-center gap-3 rounded-lg px-2.5 py-2 text-left hover:bg-state-hover";
  return (
    <li className="flex items-center gap-1 px-1.5 py-1">
      <Link
        pathname="/computers"
        options={{ searchParams: details }}
        className={rowClass}
        onClick={(event) => {
          if (shouldHandleLinkClick(event)) {
            // Both destinations belong to the device dialog already on screen.
            event.preventDefault();
            navigate(details);
          }
        }}
      >
        {content}
      </Link>
    </li>
  );
}

function RenameRemoteDevice({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const draft = useGet(remoteDeviceRenameDraft$);
  const saving = useLoadable(remoteDeviceRenameRequest$);
  const closeRename = useSet(closeRemoteDeviceRename$);
  const finishClose = useSet(finishRemoteDeviceRenameClose$);
  const setName = useSet(updateRemoteDeviceRename$);
  const rename = useSet(renameRemoteDevice$);
  const pending = saving.state === "loading";
  const name = draft?.name?.trim() ?? "";
  const canSave =
    name.length > 0 &&
    name.length <= deviceNameLimit &&
    name !== device.displayName;
  return (
    <Dialog
      open={draft?.deviceId === device.id && draft.open}
      onOpenChange={(open, details) => {
        if (open) {
          return;
        }
        if (pending) {
          details.cancel();
        } else {
          closeRename();
        }
      }}
      onOpenChangeComplete={(open) => {
        if (!open) {
          finishClose();
        }
      }}
    >
      <DialogContent maxWidth="md" showCloseButton={false}>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteDevices.renameDevice;
            })}
          </DialogTitle>
        </DialogHeader>
        <form
          className="grid gap-4"
          aria-busy={pending}
          onSubmit={onDomEventFn(async (event: FormEvent<HTMLFormElement>) => {
            event.preventDefault();
            if (canSave && !pending) {
              await rename(signal);
            }
          })}
        >
          <RemoteDeviceNameField
            name={draft?.name ?? device.displayName}
            onChange={setName}
            readOnly={pending}
          />
          {saving.state === "hasError" && (
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.remoteDevices.saveFailed;
              })}
            </p>
          )}
          <RemoteDialogFooter>
            <DialogClose render={<RemoteCancelButton disabled={pending} />} />
            <Button type="submit" disabled={!canSave} pending={pending}>
              {t(($) => {
                return $.remoteDevices.save;
              })}
            </Button>
          </RemoteDialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

interface DeviceRow {
  readonly time: number;
  readonly allowed: boolean;
  readonly summary: string;
}

function DevicePermissions({
  pending,
  device,
  row,
  onChange,
}: {
  readonly pending: boolean;
  readonly onChange: (choice: ConnectorAccountPolicyChoice) => void;
  readonly device: RemoteDirectoryDevice;
  readonly row: DeviceRow;
}) {
  const { t } = useTranslation();
  const options = useAccessPolicyOptions();
  const selected = !row.allowed
    ? "deny"
    : device.accessExpiresAt
      ? null
      : "allow-always";
  return (
    <DropdownMenuRadioGroup value={selected} onValueChange={onChange}>
      <DropdownMenuRadioItem disabled={pending} value="deny" closeOnClick>
        {t(($) => {
          return $.remoteDevices.off;
        })}
        <DropdownMenuRadioItemIndicator />
      </DropdownMenuRadioItem>
      {options.map(([value, text]) => {
        return (
          <DropdownMenuRadioItem
            key={value}
            disabled={pending}
            value={value}
            closeOnClick
          >
            {text}
            <DropdownMenuRadioItemIndicator />
          </DropdownMenuRadioItem>
        );
      })}
    </DropdownMenuRadioGroup>
  );
}

interface DeviceOptionsProps {
  readonly row: DeviceRow;
  readonly device: RemoteDirectoryDevice;
}
function DeviceMenuTrigger({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountRemoteDeviceRename$);
  return (
    <DropdownMenuTrigger
      ref={mount}
      data-device-id={device.id}
      render={
        <IconButton
          className="size-8 shrink-0"
          aria-label={t(
            ($) => {
              return $.remoteDevices.moreOptions;
            },
            { name: device.displayName },
          )}
        />
      }
    >
      <MoreHorizontal size={16} aria-hidden />
    </DropdownMenuTrigger>
  );
}

function SharingScope({ scope }: { readonly scope: RemoteAudience["scope"] }) {
  const { t } = useTranslation();
  return t(($) => {
    return scope === "private"
      ? $.remoteDevices.onlyMe
      : scope === "organization"
        ? $.remoteDevices.wholeOrganization
        : $.remoteDevices.specificMembers;
  });
}

function ShareDeviceMenuItem({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  const share = useSet(editSharing$);
  if (!device.sharing) {
    return null;
  }
  const { scope } = device.sharing;
  return (
    <DropdownMenuItem
      onClick={() => {
        share(device);
      }}
    >
      <Users size={14} aria-hidden />
      {t(($) => {
        return $.remoteDevices.shareDevice;
      })}
      <span className="ml-auto pl-2 text-right text-xs text-muted-foreground">
        <SharingScope scope={scope} />
      </span>
    </DropdownMenuItem>
  );
}

function useDeviceHistoryItem(device: RemoteDirectoryDevice) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const openHistory = useSet(openAuditHistory$);
  return (
    <DropdownMenuItem
      onClick={() => {
        detach(
          openHistory(device.id, viewSignal),
          Reason.DomCallback,
          "open device audit logs",
        );
      }}
    >
      <History aria-hidden />
      {t(($) => {
        return $.auditHistory.title;
      })}
    </DropdownMenuItem>
  );
}

function LocalDeviceActions({
  device,
  row,
  mac,
}: DeviceOptionsProps & { readonly mac: DesktopComputer }) {
  return (
    <>
      <DeviceChatButton device={device} />
      {device.services && (
        <ServicePermissionButton
          device={device}
          summary={row.summary}
          size="icon-sm"
        />
      )}
      <MacActions mac={mac}>
        <DeviceMenuTrigger device={device} />
      </MacActions>
    </>
  );
}

function DeviceOptions({
  device,
  row,
  mac,
}: DeviceOptionsProps & { readonly mac?: DesktopComputer }) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const policy = useDevicePolicy(device);
  const history = useDeviceHistoryItem(device);
  const hasActions =
    !device.services || !device.sharedWithMe || !!device.sharing;
  const openRename = useSet(openRemoteDeviceRename$);
  const [deleting, remove] = useLoadableSet(deleteRemoteDevice$);
  const pending = deleting.state === "loading";
  const label = t(($) => {
    return $.remoteDevices.deleteDevice;
  });
  return (
    <Dialog
      onOpenChange={(open, details) => {
        if (!open && pending) {
          details.cancel();
        }
      }}
    >
      <DropdownMenu>
        {mac ? (
          <LocalDeviceActions device={device} row={row} mac={mac} />
        ) : (
          <DeviceCardContent device={device} row={row} />
        )}
        <DropdownMenuContent
          align="end"
          className="min-w-48 max-w-[var(--available-width)]"
        >
          {mac && (
            <>
              <MacMenuItems mac={mac} />
              <DropdownMenuSeparator />
            </>
          )}
          {history}
          {hasActions && <DropdownMenuSeparator />}
          {!device.services && (
            <DevicePermissions
              pending={policy.pending}
              device={device}
              row={row}
              onChange={policy.onChange}
            />
          )}
          <ShareDeviceMenuItem device={device} />
          {!device.sharedWithMe && (
            <>
              {(!device.services || device.sharing) && (
                <DropdownMenuSeparator />
              )}
              <DropdownMenuItem
                onClick={() => {
                  openRename(device.id);
                }}
              >
                <Pencil size={14} aria-hidden />
                {t(($) => {
                  return $.remoteDevices.rename;
                })}
              </DropdownMenuItem>
              <DropdownMenuSeparator />
              <DialogTrigger
                nativeButton={false}
                role="menuitem"
                render={
                  <DropdownMenuItem className="text-destructive focus:text-destructive" />
                }
              >
                <Trash2 size={14} aria-hidden />
                {label}
              </DialogTrigger>
            </>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
      <DialogContent maxWidth="md" showCloseButton={false}>
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.remoteDevices.deleteTitle;
              },
              {
                device: device.displayName,
              },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteDevices.deleteDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <RemoteDialogFooter>
          <DialogClose render={<RemoteCancelButton disabled={pending} />} />
          <Button
            variant="destructive"
            pending={pending}
            onClick={() => {
              detach(remove(device.id, signal), Reason.DomCallback);
            }}
          >
            {label}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
      {policy.error && (
        <p
          role="alert"
          className="col-span-full px-4 pb-2 text-xs text-destructive"
        >
          {policy.error}
        </p>
      )}
      <RenameRemoteDevice device={device} />
    </Dialog>
  );
}

function InlineDeviceNameForm({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const mount = useSet(mountInlineDeviceRename$);
  const draft = useGet(inlineDeviceRenameDraft$);
  const setDraft = useSet(updateInlineDeviceRename$);
  const [saving, save] = useLoadableSet(renameRemoteDeviceInline$);
  const pending = saving.state === "loading";
  const name = draft?.deviceId === device.id ? draft.name : device.displayName;
  const trimmed = name.trim();
  const dirty =
    trimmed.length > 0 &&
    trimmed.length <= deviceNameLimit &&
    trimmed !== device.displayName;
  return (
    <form
      ref={mount}
      data-device-id={device.id}
      key={device.id}
      className="grid gap-1.5"
      aria-busy={pending}
      onSubmit={onDomEventFn(async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (dirty && !pending) {
          await save(device.id, name, signal);
        }
      })}
    >
      <label
        htmlFor={`device-name-${device.id}`}
        className="text-sm font-medium text-foreground"
      >
        {t(($) => {
          return $.remoteDevices.name;
        })}
      </label>
      <div className="flex items-center gap-2">
        <Input
          id={`device-name-${device.id}`}
          value={name}
          onChange={(event) => {
            setDraft(device.id, event.target.value);
          }}
          onKeyDown={(event) => {
            if (
              event.key === "Enter" &&
              (event.nativeEvent.isComposing ||
                event.nativeEvent.keyCode === 229)
            ) {
              event.preventDefault();
            }
          }}
          readOnly={pending}
          required
          maxLength={deviceNameLimit}
          className="min-w-0 flex-1"
        />
        {(dirty || pending) && (
          <Button type="submit" size="sm" disabled={!dirty} pending={pending}>
            {t(($) => {
              return $.remoteDevices.save;
            })}
          </Button>
        )}
      </div>
      {saving.state === "hasError" && (
        <p role="alert" className="text-xs text-destructive">
          {t(($) => {
            return $.remoteDevices.saveFailed;
          })}
        </p>
      )}
    </form>
  );
}

function DeleteDeviceButton({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const [deleting, remove] = useLoadableSet(deleteRemoteDevice$);
  const pending = deleting.state === "loading";
  const label = t(($) => {
    return $.remoteDevices.deleteDevice;
  });
  return (
    <Dialog
      onOpenChange={(open, details) => {
        if (!open && pending) {
          details.cancel();
        }
      }}
    >
      <DialogTrigger
        render={
          <Button
            type="button"
            variant="quiet"
            size="sm"
            className="mr-auto -ml-2 px-2 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
          />
        }
      >
        <Trash2 size={14} aria-hidden />
        {label}
      </DialogTrigger>
      <DialogContent maxWidth="md" showCloseButton={false}>
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.remoteDevices.deleteTitle;
              },
              {
                device: device.displayName,
              },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteDevices.deleteDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <RemoteDialogFooter>
          <DialogClose render={<RemoteCancelButton disabled={pending} />} />
          <Button
            variant="destructive"
            pending={pending}
            onClick={() => {
              detach(remove(device.id, signal), Reason.DomCallback);
            }}
          >
            {label}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function DeviceLink({
  target,
  label,
}: {
  readonly target: { terminal: string } | { desktop: string };
  readonly label: string;
}) {
  const mac = useGet(thisMac$);
  const openViewer = useSet(openMacViewer$);
  if (mac !== undefined) {
    return (
      <Button
        variant="outline"
        size="sm"
        onClick={() => {
          if ("desktop" in target) {
            openViewer("desktop", target.desktop);
          } else {
            openViewer("terminal", target.terminal);
          }
        }}
      >
        {label}
      </Button>
    );
  }
  const options = {
    searchParams: new URLSearchParams({
      ...directoryParams,
      pnl_type: "desktop" in target ? "desktop" : "terminal",
      pnl_connectionId: "desktop" in target ? target.desktop : target.terminal,
    }),
  };
  return (
    <Link
      pathname="/computers"
      options={options}
      className={buttonVariants({ variant: "outline", size: "sm" })}
    >
      {label}
    </Link>
  );
}
function useDeviceLinks(device: RemoteDirectoryDevice) {
  const { t } = useTranslation();
  const desktop = device.connections.find((item) => {
    return item.supportsRemoteDesktop;
  });
  const terminal = device.connections.find((item) => {
    return item.supportsTerminal;
  });
  const mac = useGet(thisMac$);
  const desktopLink = desktop &&
    getNodeCapabilities(device, desktop, now(), mac).desktop && (
      <DeviceLink
        target={{ desktop: desktop.id }}
        label={t(($) => {
          return $.remoteDesktop.title;
        })}
      />
    );
  const terminalLink = terminal &&
    getNodeCapabilities(device, terminal, now(), mac).terminal && (
      <DeviceLink
        target={{ terminal: terminal.id }}
        label={t(($) => {
          return $.webTerminal.title;
        })}
      />
    );
  if (!desktopLink && !terminalLink) {
    return null;
  }
  return (
    <>
      {terminalLink}
      {desktopLink}
    </>
  );
}

function RemoteDeviceDetails({
  device,
  time,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly time: number;
}) {
  const { t } = useTranslation();
  const close = useSet(closeDeviceDetails$);
  const links = useDeviceLinks(device);

  const allowed = deviceAccessAllowed(device, time);
  return (
    <DialogStep
      maxWidth="lg"
      onOpenChange={(open) => {
        if (!open) {
          close();
        }
      }}
    >
      <DialogHeader className="pr-8">
        <DialogTitle className="min-w-0 break-words">
          {device.displayName}
        </DialogTitle>
      </DialogHeader>
      <DialogBody className="-m-1 grid content-start gap-5 p-1">
        <div className="grid gap-4">
          {device.sharedWithMe ? (
            <span className="text-sm text-muted-foreground">
              {t(($) => {
                return $.remoteDevices.sharedWithMe;
              })}
            </span>
          ) : (
            <InlineDeviceNameForm device={device} />
          )}
          <div className="grid gap-1.5">
            <span className="text-sm font-medium text-foreground">
              {t(($) => {
                return device.services || device.ownerAccess
                  ? $.remoteDevices.quickAccess
                  : $.activity.context.access;
              })}
            </span>
            <RemoteDevicePolicyControl
              device={device}
              enabled={allowed}
              fullWidth
            />
          </div>
          {links}
        </div>
        <section className="grid gap-3 border-t border-divider pt-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h3 className="text-sm font-medium">
              {t(($) => {
                return $.remoteDevices.connections;
              })}
            </h3>
          </div>
          {device.connections.length ? (
            <ul className="divide-y divide-divider overflow-hidden rounded-xl border border-divider bg-card">
              {device.connections.map((connection) => {
                return (
                  <RemoteDeviceConnectionRow
                    key={`${connection.kind}:${connection.id}`}
                    connection={connection}
                  />
                );
              })}
            </ul>
          ) : (
            <div
              role="status"
              className="grid justify-items-center gap-1 rounded-xl border border-dashed border-divider bg-gray-50 px-4 py-6 text-center"
            >
              <p className="text-sm font-medium text-foreground">
                {t(($) => {
                  return $.remoteDevices.noConnections;
                })}
              </p>
              <p className="text-xs text-muted-foreground">
                {t(($) => {
                  return $.remoteDevices.noConnectionsHelp;
                })}
              </p>
            </div>
          )}
        </section>
      </DialogBody>
      <RemoteDialogFooter>
        {!device.sharedWithMe && <DeleteDeviceButton device={device} />}
      </RemoteDialogFooter>
    </DialogStep>
  );
}

export function useDeviceHost(paired: RemoteDeviceConnection | undefined) {
  return useNodeHost(paired?.id);
}

function useNodeHost(connectionId?: string) {
  const computers = useLastLoadable(computers$);
  const computer =
    connectionId && computers.state === "hasData"
      ? computers.data.get(connectionId)
      : undefined;
  const host = useLastLoadable(computer?.host$ ?? noComputerHost$);
  return host.state === "hasData" ? (host.data ?? undefined) : undefined;
}

function useNodeSignal(connectionId: string | undefined, name: string) {
  const host = useNodeHost(connectionId);
  const online = host ? host.status === "online" : null;
  return {
    title: useComputerTitle(name, online),
    signal: online !== null && <ComputerPresenceBadge online={online} />,
  };
}

export function ProjectComputer({
  connectionId,
  title,
}: {
  readonly connectionId: string;
  readonly title: string;
}) {
  const badge = useNodeSignal(connectionId, title);
  return (
    <span title={badge.title} className="grid size-5 shrink-0">
      <Laptop
        size={16}
        className="col-start-1 row-start-1 self-center"
        aria-hidden
      />
      {badge.signal}
    </span>
  );
}

export function OfflineNode({
  guidance = false,
  name,
  lastSeen,
  children,
}: {
  readonly name: string;
  readonly guidance?: boolean;
  readonly lastSeen?: string | null;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const relative = useGet(relativeTimeFormat$);
  const date = useGet(monthDayTimeFormat$);
  return (
    <Dialog>
      <DialogTrigger className="flex min-w-0 flex-1 items-center rounded-md text-left">
        {children}
      </DialogTrigger>
      <DialogContent maxWidth="sm">
        <DialogHeader>
          <DialogTitle>{name}</DialogTitle>
        </DialogHeader>
        <DialogBody>
          <div className="flex flex-wrap items-center gap-2 text-sm">
            <span className="size-2 rounded-full bg-muted-foreground" />
            {t(($) => {
              return $.remoteDevices.offline;
            })}
            {lastSeen && (
              <span className="ml-auto text-xs text-muted-foreground">
                {t(
                  ($) => {
                    return $.remoteDevices.lastSeen;
                  },
                  { time: formatRelativeTimestamp(lastSeen, relative, date) },
                )}
              </span>
            )}
          </div>
          {guidance && (
            <p className="mt-2 text-sm text-muted-foreground">
              {t(($) => {
                return $.computers.reconnect;
              })}
            </p>
          )}
        </DialogBody>
      </DialogContent>
    </Dialog>
  );
}
function DirectoryIdentity({
  device,
  row,
  paired,
}: DeviceOptionsProps & {
  readonly paired: RemoteDeviceConnection | undefined;
}) {
  const { t } = useTranslation();
  const host = useDeviceHost(paired);
  const online = host?.status === "online";
  const status = t(($) => {
    return online ? $.remoteDevices.online : $.remoteDevices.offline;
  });
  return (
    <span className="flex min-w-0 flex-1 items-center gap-3 py-3">
      <span className="grid size-10 shrink-0 place-items-center rounded-xl bg-nested-fill text-muted-foreground">
        {paired?.kind === "android" ? (
          <Smartphone size={20} aria-hidden />
        ) : (
          <Laptop size={20} aria-hidden />
        )}
      </span>
      <span className="grid min-w-0 gap-0.5">
        <span className="flex min-w-0 items-center gap-1.5">
          <span
            title={device.displayName}
            className="truncate text-sm font-medium"
          >
            {device.displayName}
          </span>
          {canOpenBrowserPanel(device, paired) &&
            host?.status !== "offline" && (
              <ChevronRight
                aria-hidden
                className="size-3.5 shrink-0 text-muted-foreground"
              />
            )}
        </span>
        <span className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground">
          {host && (
            <span
              key={status}
              className="inline-flex items-center gap-1.5 motion-safe:animate-thinking-in"
            >
              <span
                aria-hidden
                className={cn(
                  "size-1.5 rounded-full",
                  // The product's live/online dot (see `useNodeSignal`).
                  online ? "bg-emerald-500" : "bg-muted-foreground/60",
                )}
              />
              {status}
            </span>
          )}
          <span className="inline-flex min-w-0 items-center gap-1">
            {row.allowed ? (
              <LockKeyholeOpen className="size-3 shrink-0" aria-hidden />
            ) : (
              <LockKeyhole className="size-3 shrink-0" aria-hidden />
            )}
            <span className="sr-only">
              {t(($) => {
                return $.remoteDevices.agentAccess;
              })}{" "}
            </span>
            {row.summary}
          </span>
        </span>
      </span>
    </span>
  );
}

function DeviceChatButton({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  const open = useSet(openDeviceChat$);
  const signal = useViewSignal();
  return device.connections.length > 0 ? (
    <Button
      variant="quiet"
      size="icon-sm"
      className="shrink-0 text-foreground"
      showTooltip
      aria-label={t(($) => {
        return $.chat.newChat;
      })}
      onClick={() => {
        detach(open(device, signal), Reason.DomCallback);
      }}
    >
      <MessageCircle size={16} aria-hidden />
    </Button>
  ) : null;
}

function ComputerIdentityAndScope({
  children,
  device,
  host,
}: {
  readonly children: ReactNode;
  readonly device: RemoteDirectoryDevice;
  readonly host: ReturnType<typeof useDeviceHost>;
}) {
  const { t } = useTranslation();
  const separate = useGet(workspaceComputers$);
  const scope = !device.sharedWithMe && device.sharing?.scope;
  const version = device.software && (
    <ComputerVersion device={device} online={host?.status === "online"} />
  );
  const sharing = scope && (
    <span
      className={cn(
        "text-xs text-muted-foreground @3xl:col-start-3 @3xl:row-start-1 @3xl:px-3 @3xl:text-sm",
        separate
          ? "inline-flex items-center gap-1"
          : "col-span-full mb-2 pl-13 @3xl:col-span-1 @3xl:mb-0",
      )}
    >
      {separate &&
        (scope === "private" ? (
          <User aria-hidden className="size-3 shrink-0 @3xl:hidden" />
        ) : (
          <Users aria-hidden className="size-3 shrink-0 @3xl:hidden" />
        ))}
      <span className={separate ? "sr-only" : "@3xl:sr-only"}>
        {t(($) => {
          return $.remoteDevices.sharingScope;
        })}{" "}
      </span>
      <SharingScope scope={scope} />
    </span>
  );
  if (separate) {
    // On narrow cards, keep both properties under the name, above the actions.
    // On wide cards they participate in the same column grid as the header.
    return (
      <>
        {children}
        {(sharing || version) && (
          <div className="col-span-full row-start-2 -mt-2 mb-2 flex min-w-0 flex-wrap items-center gap-x-3 gap-y-1 pl-13 @3xl:contents">
            {sharing}
            {version && (
              <div className="flex min-w-0 flex-wrap items-center gap-1 @3xl:col-start-2 @3xl:row-start-1">
                {version}
              </div>
            )}
          </div>
        )}
      </>
    );
  }
  return (
    <>
      {version ? (
        <div className="flex min-w-0 flex-1 flex-col items-stretch @lg:flex-row @lg:items-center">
          {children}
          <div className="flex max-w-full flex-wrap items-center gap-1 pb-2 pl-13 @lg:pb-0 @lg:pl-2">
            {version}
          </div>
        </div>
      ) : (
        children
      )}
      {sharing}
    </>
  );
}

function DeviceCardContent({ device, row }: DeviceOptionsProps) {
  const selected = useGet(remotePanel$);
  const paired = device.connections[0];
  const keywords = useGet(connectorsSearch$);
  const identity = (
    <DirectoryIdentity device={device} paired={paired} row={row} />
  );
  const host = useDeviceHost(paired);
  const params = deviceLink().searchParams;
  if (keywords) {
    params.set("keywords", keywords);
  }
  if (paired) {
    params.set("pnl_type", "dashboard");
    params.set("pnl_connectionId", paired.id);
  }

  const panelSupported = canOpenBrowserPanel(device, paired);

  return (
    <>
      <ComputerIdentityAndScope device={device} host={host}>
        {!(panelSupported && paired) ? (
          identity
        ) : host?.status === "offline" ? (
          <OfflineNode
            guidance
            name={device.displayName}
            lastSeen={host.lastSeenAt}
          >
            {identity}
          </OfflineNode>
        ) : (
          <Link
            pathname="/computers"
            options={{ searchParams: params }}
            aria-current={
              paired.id === selected?.connectionId ? "true" : undefined
            }
            className="flex min-w-0 flex-1 items-center rounded-md focus-visible:outline focus-visible:outline-2 focus-visible:outline-ring"
          >
            {identity}
          </Link>
        )}
      </ComputerIdentityAndScope>
      <ComputerRowActions
        device={device}
        row={row}
        paired={paired}
        offline={host?.status === "offline"}
        keywords={keywords}
      />
    </>
  );
}

/**
 * Grid cells of a Computers row (see `DeviceEntry`). Below `@xl` the actions
 * take a second line that starts under the name, in reading order and with no
 * reserved holes, while the menu stays on the name's line. From `@xl` the
 * actions join the name's line and keep fixed slots, so each one stays in its
 * own column down the list.
 */
function ComputerRowActions({
  device,
  row,
  paired,
  offline,
  keywords,
}: DeviceOptionsProps & {
  readonly paired: RemoteDeviceConnection | undefined;
  readonly offline: boolean;
  readonly keywords: string;
}) {
  const separate = useGet(workspaceComputers$);
  const native = useGet(thisMac$) !== undefined;
  const openViewer = useSet(openMacViewer$);
  return (
    <>
      {(paired || device.services) && (
        // 44px of inset puts the New chat glyph (8px into the button) on the
        // name's 52px column: the 40px tile plus its 12px gap.
        <div
          className={cn(
            "col-span-full -mt-1 flex min-w-0 flex-wrap items-center gap-1 pb-3 pl-11 @xl:col-span-1 @xl:col-start-2 @xl:row-start-1 @xl:mt-0 @xl:flex-nowrap @xl:pb-0 @xl:pl-0 @3xl:col-start-4",
            separate ? "row-start-3" : "row-start-2",
          )}
        >
          <DeviceChatButton device={device} />
          <div className="flex gap-1 empty:hidden @xl:grid @xl:w-17 @xl:grid-cols-2 @xl:empty:grid">
            {paired && !offline && (
              <NodeActions device={device} connection={paired} time={row.time}>
                {(tab, Icon, label) => {
                  if (native) {
                    return (
                      <Button
                        key={tab}
                        showTooltip
                        variant="quiet"
                        size="icon-sm"
                        aria-label={label}
                        className={
                          tab === "desktop"
                            ? "@xl:col-start-2"
                            : "@xl:col-start-1"
                        }
                        onClick={() => {
                          openViewer(tab, paired.id);
                        }}
                      >
                        <Icon size={16} aria-hidden />
                      </Button>
                    );
                  }
                  return (
                    <TooltipProvider key={tab} delay={200}>
                      <Tooltip>
                        <TooltipTrigger
                          render={
                            <Link
                              pathname="/computers"
                              options={{
                                searchParams: new URLSearchParams({
                                  ...directoryParams,
                                  ...(keywords ? { keywords } : {}),
                                  pnl_type: tab,
                                  pnl_connectionId: paired.id,
                                }),
                              }}
                              aria-label={label}
                              className={buttonVariants({
                                variant: "quiet",
                                size: "icon-sm",
                                className:
                                  tab === "desktop"
                                    ? "@xl:col-start-2"
                                    : "@xl:col-start-1",
                              })}
                            >
                              <Icon size={16} aria-hidden />
                            </Link>
                          }
                        />
                        <TooltipContent>{label}</TooltipContent>
                      </Tooltip>
                    </TooltipProvider>
                  );
                }}
              </NodeActions>
            )}
          </div>
          {device.services ? (
            <ServicePermissionButton
              device={device}
              summary={row.summary}
              size="icon-sm"
            />
          ) : (
            <span aria-hidden className="hidden @xl:block @xl:w-8" />
          )}
        </div>
      )}
      <div className="col-start-2 row-start-1 flex @xl:col-start-3 @xl:w-8 @3xl:col-start-5">
        <DeviceMenuTrigger device={device} />
      </div>
    </>
  );
}

function DeviceEntry({
  device,
  time,
  mac,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly time: number;
  readonly mac?: DesktopComputer;
}) {
  const { t } = useTranslation();
  const allowed = deviceAccessAllowed(device, time);
  const summary = device.services
    ? serviceSummary(device.services, time)
    : allowed
      ? device.accessExpiresAt
        ? remoteDeviceAccessUntilText(device.accessExpiresAt)
        : t(($) => {
            return $.connectors.permissions.always;
          })
      : t(($) => {
          return $.remoteDevices.off;
        });
  if (mac) {
    return (
      <DeviceOptions
        device={device}
        row={{ allowed, summary, time }}
        mac={mac}
      />
    );
  }
  return (
    <div
      className={cn(
        // Bleeds 8px past the section inset so the tile and name sit on
        // the heading's line and the hover fill keeps an even margin.
        "-mx-2 grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-x-1 px-2 text-foreground transition-colors hover:bg-state-hover has-[a[aria-current=true]]:bg-state-selected @xl:grid-cols-[minmax(0,1fr)_auto_auto] @3xl:col-span-full @3xl:grid-cols-subgrid",
        computerRowRadius,
      )}
    >
      <DeviceOptions device={device} row={{ allowed, summary, time }} />
    </div>
  );
}

function DeviceGroupList({
  items,
  received,
  searching,
  directory,
  children,
}: {
  readonly items: readonly RemoteDirectoryDevice[];
  readonly received: boolean;
  readonly searching?: boolean;
  readonly directory?: boolean;
  readonly children: (device: RemoteDirectoryDevice) => ReactNode;
}) {
  const { t } = useTranslation();
  if (items.length === 0) {
    return (
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return searching
            ? $.remoteDevices.noMatches
            : received
              ? $.computers.noneShared
              : $.remoteDevices.empty;
        })}
      </p>
    );
  }
  if (!directory) {
    return (
      <div className="min-w-0 divide-y divide-divider/50">
        {items.map(children)}
      </div>
    );
  }
  return (
    <div className="min-w-0 @3xl:grid @3xl:grid-cols-[minmax(0,1fr)_auto_auto_auto_auto]">
      {!received &&
        items.some((item) => {
          return !!item.sharing;
        }) && (
          <div className="col-span-full hidden grid-cols-subgrid text-xs text-muted-foreground @3xl:grid">
            <span>
              {t(($) => {
                return $.remoteDevices.name;
              })}
            </span>
            <span className="col-start-3 px-3">
              {t(($) => {
                return $.remoteDevices.sharingScope;
              })}
            </span>
          </div>
        )}
      {items.map(children)}
    </div>
  );
}

export function DeviceDirectoryActions() {
  const catalog = useLastLoadable(computerCatalog$);
  const mac = useGet(thisMac$);
  if (!mac && catalog.state === "hasData" && !catalog.data.length) {
    return null;
  }
  return <DeviceActions />;
}

function DeviceActions() {
  return (
    <div className="flex shrink-0 items-center gap-2">
      <RemoteGuideButton variant="neutral" />
      <AddNodeDialog />
    </div>
  );
}

function DeviceGroupHint({ received }: { readonly received: boolean }) {
  const { t } = useTranslation();
  const allowance = useLastResolved(computerAllowance$);
  const mac = useGet(thisMac$);
  const showHint = received || !mac;
  if (!showHint && !allowance) {
    return null;
  }
  return (
    <div className="mb-3 flex flex-wrap items-baseline gap-x-3 gap-y-1 text-sm text-muted-foreground">
      {showHint && (
        <p>
          {t(($) => {
            return received ? $.computers.teamHint : $.computers.myHint;
          })}
        </p>
      )}
      {!received && allowance && (
        <span className="text-xs tabular-nums">
          {t(
            ($) => {
              return $.computers.registered;
            },
            { used: allowance.used, limit: allowance.limit },
          )}
        </span>
      )}
    </div>
  );
}

export function ComputerGroups({
  devices,
  children,
  add = false,
  searching = false,
}: {
  readonly devices: readonly RemoteDirectoryDevice[];
  readonly children: (device: RemoteDirectoryDevice) => ReactNode;
  readonly add?: boolean;
  readonly searching?: boolean;
}) {
  const allowance = useLastResolved(computerAllowance$);
  const separate = useGet(workspaceComputers$) && add;
  const mac = useGet(thisMac$);
  const { t } = useTranslation();
  const mine = devices.filter((device) => {
    return !device.sharedWithMe;
  });
  const shared = devices.filter((device) => {
    return device.sharedWithMe;
  });
  const groups = [
    {
      value: "mine",
      items: mine,
      title: t(($) => {
        return mac && add ? $.thisMac.others : $.computers.mine;
      }),
    },
    {
      value: "shared",
      items: shared,
      title: t(($) => {
        return separate ? $.remoteDevices.sharedWithMe : $.computers.team;
      }),
    },
  ];
  if (!add) {
    return (
      <div className="grid min-w-0 gap-6">
        {groups.map(({ value, items, title }) => {
          return (
            <section key={value} className="grid min-w-0 gap-2">
              <div className="flex items-center gap-2">
                <h2 className="text-sm font-semibold">{title}</h2>
                <span className="text-xs text-muted-foreground">
                  {value === "mine" && allowance
                    ? `${allowance.used}/${allowance.limit}`
                    : items.length}
                </span>
              </div>
              <DeviceGroupList items={items} received={value === "shared"}>
                {children}
              </DeviceGroupList>
            </section>
          );
        })}
      </div>
    );
  }
  // A search with results in just one tab should reveal those devices immediately.
  const onlyMatch = searching && (!mine.length || !shared.length);
  const initial = onlyMatch && !mine.length ? "shared" : "mine";
  return (
    <Tabs
      key={onlyMatch ? initial : "both"}
      defaultValue={initial}
      className={computerSectionClassName}
    >
      <div className="group/tabs flex min-w-0 flex-wrap items-center justify-between gap-2">
        <TabsList
          variant={separate ? "plain" : "default"}
          indicator={separate}
          activateOnFocus
          aria-label={t(($) => {
            return $.remoteDevices.title;
          })}
          className="h-auto max-w-full flex-wrap justify-start"
        >
          {groups.map(({ value, items, title }) => {
            return (
              <TabsTrigger
                key={value}
                value={value}
                data-ownership={value}
                disabled={searching && !items.length}
                className={cn(
                  "h-auto min-h-8 min-w-0 shrink whitespace-normal py-1",
                  separate && "px-2 text-[13px] sm:px-3 sm:text-sm",
                )}
              >
                {title}
                <span className="text-xs tabular-nums">{items.length}</span>
              </TabsTrigger>
            );
          })}
        </TabsList>
        {!separate && !mac && <DeviceActions />}
        {separate && allowance && !searching && mine.length > 0 && (
          <span className="hidden text-xs text-muted-foreground tabular-nums sm:group-has-[[data-ownership=mine][data-active]]/tabs:block">
            {t(
              ($) => {
                return $.computers.registered;
              },
              { used: allowance.used, limit: allowance.limit },
            )}
          </span>
        )}
      </div>
      {groups.map(({ value, items }) => {
        const received = value === "shared";
        return (
          <TabsContent key={value} value={value} className="min-w-0">
            {!separate && !searching && <DeviceGroupHint received={received} />}
            <DeviceGroupList
              items={items}
              received={received}
              searching={searching}
              directory
            >
              {children}
            </DeviceGroupList>
          </TabsContent>
        );
      })}
    </Tabs>
  );
}

function ConnectFirstDevice() {
  const { t } = useTranslation();
  return (
    <div
      className={cn(
        computerSectionClassName,
        "justify-items-center gap-3 py-12 text-center sm:py-12",
      )}
    >
      <span className="grid size-10 place-items-center rounded-xl bg-gray-50 text-muted-foreground">
        <Laptop size={20} aria-hidden />
      </span>
      <h2 className="text-base font-medium">
        {t(($) => {
          return $.computers.firstDevice;
        })}
      </h2>
      <p className="text-sm text-muted-foreground md:hidden">
        {t(($) => {
          return $.computers.deviceDescription;
        })}
      </p>
      <DeviceActions />
    </div>
  );
}

function isThisMac(
  device: RemoteDirectoryDevice,
  mac: DesktopComputer | undefined | null,
) {
  return (
    !!mac?.connectionId &&
    device.connections.some((connection) => {
      return connection.id === mac.connectionId;
    })
  );
}

export function LocalComputer({ mac }: { readonly mac: DesktopComputer }) {
  const devices = useLastResolved(computerCatalog$);
  const device = devices?.find((item) => {
    return isThisMac(item, mac);
  });
  return (
    <MacCard name={device?.displayName ?? mac.name} mac={mac}>
      {device ? (
        <DeviceEntry device={device} time={now()} mac={mac} />
      ) : (
        <MacActions mac={mac} />
      )}
    </MacCard>
  );
}

export function RemoteDeviceDirectory() {
  const separate = useGet(workspaceComputers$);
  const { t } = useTranslation();
  const load = useLoadable(computerCatalog$);
  const devices = useLastResolved(computerCatalog$);
  const search = useGet(connectorsSearch$);
  const term = search.trim().toLocaleLowerCase();
  const mac = useGet(thisMac$);
  const visible = devices?.filter((d) => {
    return !isThisMac(d, mac) && matchesRemoteDevice(d, term);
  });
  const time = now();
  const loading = load.state === "loading" && !devices;
  return (
    <section
      className="grid gap-4"
      aria-label={t(($) => {
        return $.remoteDevices.title;
      })}
    >
      <RemoteSharingDialog />
      {loading ? (
        <Skeleton className="w-full h-40 rounded-surface" />
      ) : load.state === "hasError" ? (
        <RemoteDeviceLoadError />
      ) : !mac && separate && devices?.length === 0 ? (
        <ConnectFirstDevice />
      ) : visible && (visible.length || !term) ? (
        <ComputerGroups devices={visible} add searching={!!term}>
          {(device) => {
            return <DeviceEntry key={device.id} device={device} time={time} />;
          }}
        </ComputerGroups>
      ) : (
        <p
          role="status"
          className="rounded-xl border border-dashed border-divider px-4 py-8 text-center text-sm text-muted-foreground"
        >
          {t(($) => {
            return devices?.length
              ? $.remoteDevices.noMatches
              : $.remoteDevices.empty;
          })}
        </p>
      )}
    </section>
  );
}

type PairedConnection = {
  readonly kind: RemoteDeviceConnectionKind;
  readonly id: string;
};

function PairedConnectionDetails({
  device,
  selected,
  onClose,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly selected: PairedConnection;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const relativeTimeFormat = useGet(relativeTimeFormat$);
  const monthDayTimeFormat = useGet(monthDayTimeFormat$);
  const connection = device.connections.find((item) => {
    // Older links used desktop for every host. The directory already scopes the ID.
    return (
      item.id === selected.id &&
      (item.kind === selected.kind || selected.kind === "desktop")
    );
  });
  return (
    <RemoteEditorFrame
      title={connection?.displayName ?? device.displayName}
      description={
        connection &&
        `${device.displayName} · ${connectionLabel(connection.kind)}`
      }
      onClose={onClose}
    >
      <DialogBody>
        {!connection ? (
          <p role="status">
            {t(($) => {
              return $.remoteControlSetup.resourceUnavailable;
            })}
          </p>
        ) : (
          connection.lastSeenAt && (
            <p className="text-sm text-muted-foreground">
              {t(
                ($) => {
                  return $.remoteDevices.lastSeen;
                },
                {
                  time: formatRelativeTimestamp(
                    connection.lastSeenAt,
                    relativeTimeFormat,
                    monthDayTimeFormat,
                  ),
                },
              )}
            </p>
          )
        )}
      </DialogBody>
    </RemoteEditorFrame>
  );
}

export function SelectedRemoteDevice({
  connection,
}: {
  readonly connection?: PairedConnection;
}) {
  const { t } = useTranslation();
  const id = useGet(selectedRemoteDeviceId$);
  const closeDevice = useSet(closeDeviceDetails$);
  const back = useSet(closeRemoteResource$);
  const load = useLoadable(remoteDeviceDirectory$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find((item) => {
    return item.id === id;
  });
  if (device && load.state !== "hasError") {
    if (!connection) {
      return (
        <RemoteDeviceDetails key={device.id} device={device} time={now()} />
      );
    }
    return (
      <PairedConnectionDetails
        device={device}
        selected={connection}
        onClose={back}
      />
    );
  }
  return (
    <RemoteEditorFrame
      title={t(($) => {
        return $.remoteDevices.title;
      })}
      onClose={closeDevice}
    >
      <DialogBody>
        {load.state === "loading" ? (
          <Skeleton className="h-24 w-full" />
        ) : load.state === "hasError" ? (
          <RemoteDeviceLoadError />
        ) : (
          <p role="status">
            {t(($) => {
              return $.remoteDevices.unavailable;
            })}
          </p>
        )}
      </DialogBody>
    </RemoteEditorFrame>
  );
}
