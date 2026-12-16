import { RemoteGuideButton } from "./remote-guide-button.tsx";
import {
  ComputerSectionHeader,
  computerRowRadius,
  computerSectionClassName,
} from "./computer-section.tsx";
import { encodeResourceKey } from "../../signals/audit-page/audit-page-model.ts";
import { openAuditHistory$ } from "../../signals/audit-page/audit-page-signals.ts";
import { openDeviceChat$ } from "../../signals/okou-page/device-chat.ts";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import {
  computerDirectoryPath$,
  computersEnabled$,
} from "../../signals/computers.ts";
import { ComputerVersion } from "./computer-version.tsx";
import { NodeActions } from "./remote-node-actions.tsx";
import { dashboardConnection$ } from "../../signals/remote-node.ts";
import { networkQuality } from "@okouai/core/node-tunnel/network-quality";
import { RemoteSharingDialog } from "./remote-sharing.tsx";
import { editSharing$ } from "../../signals/remote-sharing.ts";
import {
  serviceSummary,
  ServicePermissionButton,
  ServicePolicyControl,
} from "./remote-service-permissions.tsx";
import { ResourcePreview } from "./node-resources.tsx";

import { buttonVariants } from "@okouai/ui/components/ui/button";
import type { ConnectorAccountPolicyChoice } from "@okouai/api-contracts/contracts/chat-connector-access";
import type {
  RemoteDeviceAccess,
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Badge,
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
  surfaceVariants,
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
  type LucideIcon,
  MessageCircle,
  History,
  MoreHorizontal,
  ChevronRight,
  Laptop,
  LockKeyhole,
  LockKeyholeOpen,
  Monitor,
  SquareTerminal,
  Pencil,
  Users,
  Smartphone,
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
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  composerRemoteDeviceClock$,
  mountComposerRemoteDeviceExpiry$,
  closeDeviceDetails$,
  deviceAccessAllowed,
  inlineDeviceRenameDraft$,
  closeRemoteDeviceRename$,
  deleteRemoteDevice$,
  finishRemoteDeviceRenameClose$,
  computerAllowance$,
  invalidateRemoteDeviceDirectory$,
  mountRemoteDeviceRename$,
  mountRemoteHostStatus$,
  remoteHostStatus$,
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

export function connectionKindLabel(kind: RemoteDeviceConnectionKind) {
  switch (kind) {
    case "desktop": {
      return i18n.t(($) => {
        return $.remoteControlSetup.computerUse;
      });
    }
    case "ios": {
      return i18n.t(($) => {
        return $.remoteDevices.ios;
      });
    }
  }
}

export const connectionIcons = {
  desktop: Laptop,
  ios: Smartphone,
} as const;

function matchesConnection(connection: RemoteDeviceConnection, term: string) {
  return [
    connection.displayName,
    connection.kind,
    connectionKindLabel(connection.kind),
  ].some((text) => {
    return text.toLocaleLowerCase().includes(term);
  });
}
export function matchesRemoteDevice(
  device: Pick<RemoteDeviceDirectoryItem, "displayName" | "connections">,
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

function useDevicePolicy(device: RemoteDeviceDirectoryItem) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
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
  readonly device: RemoteDeviceDirectoryItem;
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
  const directoryPath =
    useLastResolved(computerDirectoryPath$) ?? "/connectors";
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
  const Icon = connectionIcons[connection.kind];
  const kind = connectionKindLabel(connection.kind);
  const content = (
    <>
      <span className="grid size-8 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50">
        <Icon size={16} aria-hidden />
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
        pathname={directoryPath}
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
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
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
      <DialogContent
        maxWidth="md"
        showCloseButton={false}
        finalFocus={() => {
          return document.getElementById(`device-options-${device.id}`);
        }}
      >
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
  readonly device: RemoteDeviceDirectoryItem;
  readonly row: DeviceRow;
}) {
  const { t } = useTranslation();
  // Put the indefinite grant after the time-limited choices.
  const options = [...useAccessPolicyOptions()].sort(([left], [right]) => {
    return Number(left === "allow-always") - Number(right === "allow-always");
  });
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
  readonly device: RemoteDeviceDirectoryItem;
}
function DeviceMenuTrigger({
  device,
}: {
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountRemoteDeviceRename$);
  return (
    <DropdownMenuTrigger
      ref={mount}
      data-device-id={device.id}
      id={`device-options-${device.id}`}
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

function ShareDeviceMenuItem({
  device,
}: {
  readonly device: RemoteDeviceDirectoryItem;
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
        {t(($) => {
          return scope === "private"
            ? $.remoteDevices.onlyMe
            : scope === "organization"
              ? $.remoteDevices.wholeOrganization
              : $.remoteDevices.specificMembers;
        })}
      </span>
    </DropdownMenuItem>
  );
}

function useDeviceHistoryItem(device: RemoteDeviceDirectoryItem) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const openHistory = useSet(openAuditHistory$);
  return (
    <DropdownMenuItem
      onClick={() => {
        detach(
          openHistory(
            {
              type: "remote_device",
              resourceKey: encodeResourceKey("remote_device", device.id),
            },
            pageSignal,
          ),
          Reason.DomCallback,
          "open device access history",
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

function DeviceOptions({ device, row }: DeviceOptionsProps) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const policy = useDevicePolicy(device);
  const sidebar = useLastResolved(computersEnabled$);
  // Resolve terminal availability before the popup mounts so Base UI focuses the first visible action.
  const shortcuts = useDeviceLinks(device, true);
  const history = useDeviceHistoryItem(device);
  const links = sidebar ? history : shortcuts;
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
        <DeviceCardContent
          device={device}
          row={row}
          showMenu={!!links || hasActions}
        />
        <DropdownMenuContent
          align="end"
          className="min-w-48 max-w-[var(--available-width)]"
        >
          {links}
          {links && hasActions && <DropdownMenuSeparator />}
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
      <DialogContent
        maxWidth="md"
        showCloseButton={false}
        finalFocus={() => {
          return document.getElementById(`device-options-${device.id}`);
        }}
      >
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
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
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
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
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
  icon: Icon,
  menu,
}: {
  readonly target: { terminal: string } | { desktop: string };
  readonly label: string;
  readonly icon: LucideIcon;
  readonly menu: boolean;
}) {
  const directoryPath =
    useLastResolved(computerDirectoryPath$) ?? "/connectors";
  const options = {
    searchParams: new URLSearchParams({
      ...directoryParams,
      ...target,
      sidebar: "1",
    }),
  };
  return menu ? (
    <DropdownMenuItem
      render={<Link pathname={directoryPath} options={options} />}
    >
      <Icon aria-hidden />
      {label}
    </DropdownMenuItem>
  ) : (
    <Link
      pathname={directoryPath}
      options={options}
      className={buttonVariants({ variant: "outline", size: "sm" })}
    >
      {label}
    </Link>
  );
}

function useDeviceLinks(device: RemoteDeviceDirectoryItem, menu = false) {
  const { t } = useTranslation();
  const desktop = device.connections.find((item) => {
    return item.kind === "desktop" && item.supportsRemoteDesktop;
  });
  const terminal = device.connections.find((item) => {
    return item.kind === "desktop" && item.supportsTerminal;
  });
  const desktopLink = desktop &&
    (device.ownerAccess || deviceAccessAllowed(device, now(), "desktop")) && (
      <DeviceLink
        menu={menu}
        target={{ desktop: desktop.id }}
        icon={Monitor}
        label={t(($) => {
          return $.remoteDesktop.title;
        })}
      />
    );
  const terminalLink = terminal && (
    <DeviceLink
      menu={menu}
      target={{ terminal: terminal.id }}
      icon={SquareTerminal}
      label={t(($) => {
        return $.webTerminal.title;
      })}
    />
  );
  if (!desktopLink && !terminalLink) {
    return null;
  }
  return menu ? (
    <>
      {desktopLink}
      {terminalLink}
    </>
  ) : (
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
  readonly device: RemoteDeviceDirectoryItem;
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
            <InlineDeviceNameForm key={device.displayName} device={device} />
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

function SignalBars({
  ms,
  compact = false,
}: {
  readonly ms: number;
  readonly compact?: boolean;
}) {
  const quality = networkQuality(ms);
  const good = quality === "fast";
  const slow = quality === "slow";
  const heights = compact
    ? ["h-0.75", "h-1.5", "h-2.25"]
    : ["h-1", "h-1.75", "h-2.5", "h-3.25"];
  const bars = good ? heights.length : slow ? 1 : 2;
  return (
    <span
      aria-hidden
      className={cn(
        "inline-flex items-end gap-px",
        good
          ? "text-emerald-600 dark:text-emerald-400"
          : slow
            ? "text-destructive"
            : "text-amber-600 dark:text-amber-400",
      )}
    >
      {heights.map((height, index) => {
        return (
          <span
            key={height}
            className={cn(
              "w-0.5 rounded-xs",
              height,
              index < bars ? "bg-current" : "bg-muted-foreground/25",
            )}
          />
        );
      })}
    </span>
  );
}

function NetworkQuality({ ms }: { readonly ms: number }) {
  const { t } = useTranslation();
  const quality = networkQuality(ms);
  const good = quality === "fast";
  const slow = quality === "slow";
  const label = good
    ? t(($) => {
        return $.remoteDevices.fast;
      })
    : slow
      ? t(($) => {
          return $.remoteDevices.slow;
        })
      : t(($) => {
          return $.remoteDevices.fair;
        });
  const hint = t(($) => {
    return $.remoteDevices.latencyHelp;
  });
  return (
    <span
      title={hint}
      className="inline-flex items-center gap-1 whitespace-nowrap tabular-nums"
    >
      <SignalBars ms={ms} />
      <span className="sr-only">{label}</span>
      <span>
        {t(
          ($) => {
            return $.remoteDevices.latencyMs;
          },
          { ms },
        )}
      </span>
      <span className="sr-only">{hint}</span>
    </span>
  );
}

function SharingLabel({
  device,
}: {
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  if (
    !device.sharedWithMe &&
    (!device.sharing || device.sharing.scope === "private")
  ) {
    return null;
  }
  return (
    <span className="max-w-full shrink-0 truncate rounded-md bg-muted px-1.5 text-[11px]/4 font-medium text-muted-foreground">
      {t(($) => {
        return device.sharedWithMe
          ? $.remoteDevices.sharedWithMe
          : $.remoteDevices.shared;
      })}
    </span>
  );
}

export function useDeviceHost(paired: RemoteDeviceConnection | undefined) {
  return useNodeHost(paired?.kind === "desktop" ? paired.id : undefined);
}

function useNodeHost(connectionId?: string) {
  const hosts = useLastLoadable(remoteHostStatus$);
  return connectionId && hosts.state === "hasData"
    ? hosts.data?.get(connectionId)
    : undefined;
}

function useNodeSignal(connectionId: string | undefined, name: string) {
  const { t } = useTranslation();
  const host = useNodeHost(connectionId);
  if (!host) {
    return { title: name, signal: null };
  }
  const online = host.status === "online";
  const ms = online ? host.ablyLatencyMs : undefined;
  const status = t(($) => {
    return online ? $.remoteDevices.online : $.remoteDevices.offline;
  });
  const detail =
    ms === undefined
      ? status
      : t(
          ($) => {
            return $.remoteDevices.latencyMs;
          },
          { ms },
        );
  return {
    title: `${name} · ${detail}`,
    signal: (
      <span
        className={cn(
          "col-start-1 row-start-1 inline-flex place-self-end rounded-sm ring-1 ring-background",
          ms === undefined ? "size-1.5 rounded-full" : "bg-background",
          ms === undefined &&
            (online ? "bg-emerald-500" : "bg-muted-foreground"),
        )}
      >
        <span className="sr-only">{status}</span>
        {ms !== undefined && <SignalBars ms={ms} compact />}
      </span>
    ),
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

function DeviceStatus({
  device,
  paired,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly paired: RemoteDeviceConnection | undefined;
}) {
  const { t } = useTranslation();
  const relative = useGet(relativeTimeFormat$);
  const date = useGet(monthDayTimeFormat$);
  const host = useDeviceHost(paired);
  const online = host?.status === "online";
  const lastSeen = host?.lastSeenAt ?? paired?.lastSeenAt;
  const latency =
    online && host.ablyLatencyMs !== undefined ? (
      <NetworkQuality ms={host.ablyLatencyMs} />
    ) : null;
  return (
    <span className="col-start-2 flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 text-xs text-muted-foreground empty:hidden">
      {host && (
        <span className={latency ? "sr-only" : undefined}>
          {t(($) => {
            return online ? $.remoteDevices.online : $.remoteDevices.offline;
          })}
        </span>
      )}
      {device.supportsResources && host?.status !== "offline" ? (
        <ResourcePreview id={device.id} name={device.displayName}>
          {latency}
        </ResourcePreview>
      ) : (
        latency
      )}
      {!online && lastSeen && (
        <span>
          {t(
            ($) => {
              return $.remoteDevices.lastSeen;
            },
            { time: formatRelativeTimestamp(lastSeen, relative, date) },
          )}
        </span>
      )}
    </span>
  );
}

export function DeviceIdentity({
  listRow = false,
  path,
  device,
  paired,
  className,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly paired: RemoteDeviceConnection | undefined;
  readonly className?: string;
  readonly listRow?: boolean;
  readonly path?: string;
}) {
  const Icon = connectionIcons[paired?.kind ?? "desktop"];
  const badge = useNodeSignal(
    listRow && paired?.kind === "desktop" ? paired.id : undefined,
    device.displayName,
  );
  return (
    <div
      title={listRow ? badge.title : undefined}
      className={cn(
        "grid grid-cols-[auto_minmax(0,1fr)] content-center items-center gap-x-2.5 gap-y-1.5",
        listRow && "gap-x-2 @container",
        className,
      )}
    >
      <span
        className={cn(
          "col-start-1 row-start-1 flex items-center justify-center",
          listRow && "size-8 rounded-lg bg-nested-fill text-muted-foreground",
        )}
      >
        <Icon size={listRow ? 16 : 20} aria-hidden />
      </span>
      <div
        className={cn(
          "flex min-w-0",
          listRow
            ? "flex-col items-start gap-0.5 @xs:flex-row @xs:items-center @xs:gap-2"
            : "items-center gap-2.5",
        )}
      >
        <span
          className="min-w-0 max-w-full truncate text-sm font-medium"
          title={badge.title}
        >
          {device.displayName}
        </span>
        {path && (
          <span
            title={path}
            className="max-w-full truncate text-xs text-muted-foreground"
          >
            {path}
          </span>
        )}
        <SharingLabel device={device} />
      </div>
      {listRow ? (
        badge.signal && (
          <span className="col-start-1 row-start-1 grid size-8">
            {badge.signal}
          </span>
        )
      ) : (
        <DeviceStatus device={device} paired={paired} />
      )}
    </div>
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
  const latency = online ? host.ablyLatencyMs : undefined;
  const Icon = connectionIcons[paired?.kind ?? "desktop"];
  const status = t(($) => {
    return online ? $.remoteDevices.online : $.remoteDevices.offline;
  });
  return (
    <span className="flex min-w-0 flex-1 items-center gap-3 py-3">
      <span className="grid size-10 shrink-0 place-items-center rounded-xl bg-nested-fill text-muted-foreground">
        <Icon size={20} aria-hidden />
      </span>
      <span className="grid min-w-0 gap-0.5">
        <span className="flex min-w-0 items-center gap-1.5">
          <span
            title={device.displayName}
            className="truncate text-sm font-medium"
          >
            {device.displayName}
          </span>
          {!device.sharedWithMe &&
            device.sharing &&
            device.sharing.scope !== "private" && (
              <Badge className="text-xs text-muted-foreground">
                {t(($) => {
                  return $.remoteDevices.shared;
                })}
              </Badge>
            )}
          {paired?.kind === "desktop" && host?.status !== "offline" && (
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
          {latency !== undefined && (
            <span
              title={t(($) => {
                return $.remoteDevices.latencyHelp;
              })}
              className="tabular-nums"
            >
              {t(
                ($) => {
                  return $.remoteDevices.latencyMs;
                },
                { ms: latency },
              )}
            </span>
          )}
          {paired?.kind === "ios" && connectionKindLabel(paired.kind)}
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
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const open = useSet(openDeviceChat$);
  const signal = useGet(pageSignal$);
  const enabled = useLastResolved(computersEnabled$);
  const label = t(($) => {
    return $.chat.newChat;
  });
  return enabled &&
    device.connections.some((c) => {
      return c.kind === "desktop";
    }) ? (
    <Button
      variant="quiet"
      size="sm"
      className="shrink-0 text-foreground"
      aria-label={label}
      onClick={() => {
        detach(open(device, signal), Reason.DomCallback);
      }}
    >
      <MessageCircle size={16} aria-hidden />
      <span>{label}</span>
    </Button>
  ) : null;
}

function ComputerIdentityWithVersion({
  children,
  device,
  sidebar,
  host,
}: {
  readonly children: ReactNode;
  readonly device: RemoteDeviceDirectoryItem;
  readonly sidebar: boolean | undefined;
  readonly host: ReturnType<typeof useDeviceHost>;
}) {
  if (!sidebar || !device.software) {
    return children;
  }
  return (
    <div className="flex min-w-0 flex-1 flex-col items-stretch @lg:flex-row @lg:items-center">
      {children}
      <div className="flex max-w-full flex-wrap items-center gap-1 pb-2 pl-13 @lg:pb-0 @lg:pl-2">
        <ComputerVersion device={device} online={host?.status === "online"} />
      </div>
    </div>
  );
}

function DeviceCardContent({
  device,
  row,
  showMenu,
}: DeviceOptionsProps & { readonly showMenu: boolean }) {
  const directoryPath =
    useLastResolved(computerDirectoryPath$) ?? "/connectors";
  const sidebar = useLastResolved(computersEnabled$);
  const selected = useGet(dashboardConnection$);
  const paired =
    device.connections.find((c) => {
      return c.kind === "desktop";
    }) ?? device.connections[0];
  const keywords = useGet(connectorsSearch$);
  const identity = sidebar ? (
    <DirectoryIdentity device={device} paired={paired} row={row} />
  ) : (
    <DeviceIdentity
      device={device}
      paired={paired}
      className="min-w-0 flex-1 px-4 py-3"
    />
  );
  const host = useDeviceHost(paired);
  const params = deviceLink().searchParams;
  if (keywords) {
    params.set("keywords", keywords);
  }
  if (paired) {
    params.set("node", paired.id);
  }
  params.set("sidebar", "1");
  return (
    <>
      <ComputerIdentityWithVersion
        device={device}
        sidebar={sidebar}
        host={host}
      >
        {sidebar && host?.status === "offline" ? (
          <OfflineNode
            guidance
            name={device.displayName}
            lastSeen={host.lastSeenAt}
          >
            {identity}
          </OfflineNode>
        ) : sidebar && paired?.kind === "desktop" ? (
          <Link
            pathname={directoryPath}
            options={{ searchParams: params }}
            aria-current={paired.id === selected ? "true" : undefined}
            className="flex min-w-0 flex-1 items-center rounded-md focus-visible:outline focus-visible:outline-2 focus-visible:outline-ring"
          >
            {identity}
          </Link>
        ) : (
          identity
        )}
      </ComputerIdentityWithVersion>
      <DirectoryActions
        device={device}
        row={row}
        showMenu={showMenu}
        paired={paired}
        sidebar={!!sidebar}
        directoryPath={directoryPath}
        offline={host?.status === "offline"}
        keywords={keywords}
      />
    </>
  );
}

function DirectoryActions({
  device,
  row,
  showMenu,
  paired,
  sidebar,
  directoryPath,
  offline,
  keywords,
}: DeviceOptionsProps & {
  readonly showMenu: boolean;
  readonly paired: RemoteDeviceConnection | undefined;
  readonly sidebar: boolean;
  readonly directoryPath: "/computers" | "/connectors";
  readonly offline: boolean;
  readonly keywords: string;
}) {
  if (sidebar) {
    return (
      <ComputerRowActions
        device={device}
        row={row}
        showMenu={showMenu}
        paired={paired}
        directoryPath={directoryPath}
        offline={offline}
        keywords={keywords}
      />
    );
  }
  return (
    <div className="flex min-h-11 items-center justify-end gap-1 border-t border-border/50 py-1.5 pr-2 pl-5">
      <DeviceChatButton device={device} />
      {device.services ? (
        <ServicePermissionButton device={device} summary={row.summary} />
      ) : (
        <DevicePolicySummary device={device} row={row} />
      )}
      {showMenu && <DeviceMenuTrigger device={device} />}
    </div>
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
  showMenu,
  paired,
  directoryPath,
  offline,
  keywords,
}: DeviceOptionsProps & {
  readonly showMenu: boolean;
  readonly paired: RemoteDeviceConnection | undefined;
  readonly directoryPath: "/computers" | "/connectors";
  readonly offline: boolean;
  readonly keywords: string;
}) {
  const desktop = paired?.kind === "desktop";
  return (
    <>
      {(desktop || device.services) && (
        // 40px of inset puts the New chat glyph (12px into the button) on the
        // name's 52px column: the 40px tile plus its 12px gap.
        <div className="col-span-full row-start-2 -mt-1 flex min-w-0 flex-wrap items-center gap-1 pb-3 pl-10 @xl:col-span-1 @xl:col-start-2 @xl:row-start-1 @xl:mt-0 @xl:flex-nowrap @xl:pb-0 @xl:pl-0">
          <DeviceChatButton device={device} />
          <div className="flex gap-1 empty:hidden @xl:grid @xl:w-17 @xl:grid-cols-2 @xl:empty:grid">
            {desktop && !offline && (
              <NodeActions device={device} connection={paired} time={row.time}>
                {(tab, Icon, label) => {
                  return (
                    <TooltipProvider key={tab} delay={200}>
                      <Tooltip>
                        <TooltipTrigger
                          render={
                            <Link
                              pathname={directoryPath}
                              options={{
                                searchParams: new URLSearchParams({
                                  ...directoryParams,
                                  ...(keywords ? { keywords } : {}),
                                  [tab]: paired.id,
                                  sidebar: "1",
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
      <div className="col-start-2 row-start-1 flex @xl:col-start-3 @xl:w-8">
        {showMenu && <DeviceMenuTrigger device={device} />}
      </div>
    </>
  );
}

function DevicePolicySummary({ device, row }: DeviceOptionsProps) {
  const { t } = useTranslation();
  const { allowed, summary } = row;
  const Lock = allowed ? LockKeyholeOpen : LockKeyhole;
  return (
    <span
      className={cn(
        "inline-flex min-w-0 items-center gap-1.5 text-xs tabular-nums",
        !allowed && "text-muted-foreground",
      )}
      aria-label={t(
        ($) => {
          return $.remoteDevices.policy;
        },
        { device: device.displayName, status: summary },
      )}
    >
      <Lock size={14} className="shrink-0" aria-hidden />
      {!allowed
        ? t(($) => {
            return $.remoteDevices.accessOff;
          })
        : device.accessExpiresAt
          ? summary
          : t(($) => {
              return $.remoteDevices.alwaysAllowed;
            })}
    </span>
  );
}

function DeviceEntry({
  device,
  time,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly time: number;
}) {
  const { t } = useTranslation();
  const sidebar = useLastResolved(computersEnabled$);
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
  return (
    <div
      className={
        sidebar
          ? cn(
              // Bleeds 8px past the section inset so the tile and name sit on
              // the heading's line and the hover fill keeps an even margin.
              "-mx-2 grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-x-1 px-2 text-foreground transition-colors hover:bg-state-hover has-[a[aria-current=true]]:bg-state-selected @xl:grid-cols-[minmax(0,1fr)_auto_auto]",
              computerRowRadius,
            )
          : surfaceVariants({ className: "flex min-w-0 flex-col" })
      }
    >
      <DeviceOptions device={device} row={{ allowed, summary, time }} />
    </div>
  );
}

export function useDeviceExpiry(
  allowed: readonly RemoteDeviceDirectoryItem[] | undefined,
) {
  const mountExpiry = useSet(mountComposerRemoteDeviceExpiry$);
  const clock = useGet(composerRemoteDeviceClock$);
  const time = now();
  const nextExpiry = allowed
    ?.flatMap((device) => {
      return device.services
        ? device.services.map((service) => {
            return service.expiresAt;
          })
        : [device.accessExpiresAt];
    })
    .reduce<string | null>((earliest, expiresAt) => {
      return expiresAt &&
        Date.parse(expiresAt) > time &&
        (!earliest || Date.parse(expiresAt) < Date.parse(earliest))
        ? expiresAt
        : earliest;
    }, null);
  return (
    nextExpiry && (
      <time
        hidden
        dateTime={nextExpiry}
        key={`${nextExpiry}:${clock}`}
        ref={mountExpiry}
      />
    )
  );
}

export function ComputerGroups({
  devices,
  children,
  add = false,
  searching = false,
}: {
  readonly devices: readonly RemoteDeviceDirectoryItem[];
  readonly children: (device: RemoteDeviceDirectoryItem) => ReactNode;
  readonly add?: boolean;
  readonly searching?: boolean;
}) {
  const allowance = useLastResolved(computerAllowance$);
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 gap-6">
      {[false, true].map((shared) => {
        const group = devices.filter((device) => {
          return Boolean(device.sharedWithMe) === shared;
        });
        const list = group.length ? (
          <div className={cn("min-w-0", !add && "divide-y divide-divider/50")}>
            {group.map(children)}
          </div>
        ) : (
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return searching
                ? $.remoteDevices.noMatches
                : shared
                  ? $.computers.noneShared
                  : $.remoteDevices.empty;
            })}
          </p>
        );
        if (add) {
          return (
            <section
              key={shared ? "team" : "mine"}
              className={computerSectionClassName}
            >
              <ComputerSectionHeader
                title={t(($) => {
                  return shared ? $.computers.teamTitle : $.computers.myTitle;
                })}
                count={
                  !shared && allowance && !searching
                    ? t(
                        ($) => {
                          return $.computers.registered;
                        },
                        { used: allowance.used, limit: allowance.limit },
                      )
                    : group.length
                }
                description={
                  searching
                    ? undefined
                    : t(($) => {
                        return shared
                          ? $.computers.teamHint
                          : $.computers.myHint;
                      })
                }
                actions={
                  !shared && (
                    <>
                      <RemoteGuideButton variant="neutral" />
                      <AddNodeDialog />
                    </>
                  )
                }
              />
              {list}
            </section>
          );
        }
        return (
          <section
            key={shared ? "team" : "mine"}
            className="grid min-w-0 gap-2"
          >
            <div className="flex items-center gap-2">
              <h2 className="text-sm font-semibold">
                {t(($) => {
                  return shared ? $.computers.team : $.computers.mine;
                })}
              </h2>
              <span className="text-xs text-muted-foreground">
                {!shared && allowance
                  ? `${allowance.used}/${allowance.limit}`
                  : group.length}
              </span>
            </div>
            {list}
          </section>
        );
      })}
    </div>
  );
}

export function RemoteDeviceDirectory() {
  const computers = useLastResolved(computersEnabled$);
  const { t } = useTranslation();
  const monitor = useSet(mountRemoteHostStatus$);
  const load = useLoadable(remoteDeviceDirectory$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const search = useGet(connectorsSearch$);
  const term = search.trim().toLocaleLowerCase();
  const visible = devices?.filter((d) => {
    return matchesRemoteDevice(d, term);
  });
  const hasDesktop = visible?.some((device) => {
    return device.connections.some((item) => {
      return item.kind === "desktop";
    });
  });
  const time = now();
  const expiry = useDeviceExpiry(
    visible?.filter((device) => {
      return deviceAccessAllowed(device, time);
    }),
  );
  const loading = load.state === "loading" && !devices;
  return (
    <section
      className="grid gap-4"
      aria-label={t(($) => {
        return $.remoteDevices.title;
      })}
    >
      {expiry}
      <RemoteSharingDialog />
      {loading ? (
        <Skeleton
          className={cn("w-full", computers ? "h-40 rounded-surface" : "h-28")}
        />
      ) : load.state === "hasError" ? (
        <RemoteDeviceLoadError />
      ) : computers && visible && (visible.length || !term) ? (
        <div ref={hasDesktop ? monitor : undefined}>
          <ComputerGroups devices={visible} add searching={!!term}>
            {(device) => {
              return (
                <DeviceEntry key={device.id} device={device} time={time} />
              );
            }}
          </ComputerGroups>
        </div>
      ) : visible?.length ? (
        <div
          ref={hasDesktop ? monitor : undefined}
          className="grid min-w-0 grid-cols-[repeat(auto-fill,minmax(min(100%,17rem),1fr))] gap-3"
        >
          {visible.map((device) => {
            return <DeviceEntry key={device.id} device={device} time={time} />;
          })}
        </div>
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
  readonly kind: "desktop" | "ios";
  readonly id: string;
};

function PairedConnectionDetails({
  device,
  selected,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly selected: PairedConnection;
}) {
  const { t } = useTranslation();
  const close = useSet(closeRemoteResource$);
  const relativeTimeFormat = useGet(relativeTimeFormat$);
  const monthDayTimeFormat = useGet(monthDayTimeFormat$);
  const connection = device.connections.find((item) => {
    return item.kind === selected.kind && item.id === selected.id;
  });
  return (
    <RemoteEditorFrame
      title={connection?.displayName ?? connectionKindLabel(selected.kind)}
      description={`${device.displayName} · ${connectionKindLabel(selected.kind)}`}
      onClose={close}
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
  if (device && devices && load.state !== "hasError") {
    if (connection) {
      return <PairedConnectionDetails device={device} selected={connection} />;
    }
    return <RemoteDeviceDetails key={device.id} device={device} time={now()} />;
  }
  return (
    <RemoteEditorFrame
      title={t(($) => {
        return $.remoteDevices.title;
      })}
      onClose={connection ? back : closeDevice}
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
