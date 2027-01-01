import { useDeviceAccessTime } from "./device-access-expiry.tsx";
import { ApiError } from "../../lib/api-error.ts";
import { createDevicePresenceScope } from "../../signals/computer-presence.ts";
import type { RemoteDeviceRow } from "@okouai/api-contracts/contracts/remote-device-sync";
import { SIDEBAR_MENU_REVEAL_CLASS } from "./sidebar-surface.ts";
import { workspaceModeEnabled$ } from "../../signals/external/feature-switch.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { AgentSessionMenu } from "./agent-session-menu.tsx";
import { RemoteGuideButton } from "./remote-guide-button.tsx";
import {
  computerRowRadius,
  computerSectionClassName,
} from "./computer-section.tsx";
import { openAuditHistory$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { openDeviceChat$ } from "../../signals/okou-page/device-chat.ts";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { ComputerVersion } from "./computer-version.tsx";
import { thisMac$ } from "../../signals/desktop-computer.ts";
import { NodeActions, getNodeCapabilities } from "./remote-node-actions.tsx";
import {
  openDirectoryViewer$,
  remotePanel$,
} from "../../signals/remote-node.ts";
import {
  ComputerPresenceBadge,
  useComputerTitle,
} from "./computer-identity.tsx";
import {
  computers$,
  noComputerOnline$,
} from "../../signals/computer-signals.ts";
import { RemoteSharingDialog } from "./remote-sharing.tsx";
import { editSharing$ } from "../../signals/remote-sharing.ts";
import {
  serviceSummary,
  ServiceChoices,
  ServicePermissionButton,
  ServicePolicyControl,
} from "./remote-service-permissions.tsx";

import { buttonVariants } from "@okouai/ui/components/ui/button";
import type {
  RemoteAudience,
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Popover,
  PopoverContent,
  PopoverTrigger,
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
  DialogFlow,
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
  Building2,
  UserRound,
  UsersRound,
  Users,
  Trash2,
} from "lucide-react";
import type { FormEvent, MouseEvent, ReactNode } from "react";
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
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  canOpenBrowserPanel,
  computerCatalog$,
  ownedComputerRows$,
  ownedLiveById$,
  sharedDevices$,
} from "../../signals/remote-device-directory.ts";
import {
  closeDeviceDetails$,
  deviceAccessAllowed,
  inlineDeviceRenameDraft$,
  closeRemoteDeviceRename$,
  deleteRemoteDevice$,
  finishRemoteDeviceRenameClose$,
  invalidateRemoteDeviceDirectory$,
  type DeviceMenuSurface,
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
  updateRemoteDeviceRename$,
} from "../../signals/remote-devices.ts";
import {
  closeRemoteResource$,
  remoteResource$,
  remoteResourceSearchParams,
} from "../../signals/remote-resource-detail.ts";
import { searchParams$, updateSearchParams$ } from "../../signals/route.ts";
import { detach, onDomEventFn, Reason } from "../../signals/utils.ts";
import { connectorsSearch$ } from "../../signals/okou-page/settings/connectors.ts";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import { Link } from "../router/link.tsx";
import { shouldHandleLinkClick } from "../router/link-click.ts";

const directoryParams = Object.freeze({ scope: "remote-control" });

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

export function remoteDeviceAccessUntilText(expiresAt: string): string {
  return i18n.t(
    ($) => {
      return $.remoteDevices.accessUntil;
    },
    {
      time: formatLocalDateTime(expiresAt),
    },
  );
}

const computersPagePresence = createDevicePresenceScope();

export function sharingIconForScope(scope: RemoteAudience["scope"]) {
  return sharingIcons[scope];
}

export function ownedSidebarScope(
  row: Pick<RemoteDeviceRow, "hostKind" | "sharing">,
): RemoteAudience["scope"] | undefined {
  if (row.sharing) {
    return row.sharing.scope;
  }
  if (row.hostKind === "desktop" || row.hostKind === "standalone") {
    return "private";
  }
  return undefined;
}

export function pendingOwnedDevice(
  row: RemoteDeviceRow,
): RemoteDirectoryDevice {
  return {
    id: row.id,
    displayName: row.displayName,
    accessAllowed: false,
    accessExpiresAt: null,
    sharing: row.sharing,
    connections: [
      {
        id: row.id,
        kind: row.hostKind,
        displayName: row.displayName,
        lastSeenAt: null,
      },
    ],
  };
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
  surface = "directory",
}: {
  readonly surface?: DeviceMenuSurface;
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
      open={
        draft?.deviceId === device.id && draft.surface === surface && draft.open
      }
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

interface DeviceOptionsProps {
  readonly row: DeviceRow;
  readonly device: RemoteDirectoryDevice;
}

const sharingIcons = Object.freeze({
  private: UserRound,
  organization: Building2,
  members: UsersRound,
});

function deviceMenuScope(
  device: RemoteDirectoryDevice,
  surface: DeviceMenuSurface,
) {
  if (device.sharedWithMe) {
    return;
  }
  // Computers without sharing support are owner-only. Only a policy from
  // the directory makes that scope editable.
  const kind = device.connections[0]?.kind;
  if (
    surface === "sidebar" &&
    !device.sharing &&
    (kind === "desktop" || kind === "standalone")
  ) {
    return "private";
  }
  return device.sharing?.scope;
}

function DeviceMenuTrigger({
  device,
  surface = "directory",
  indicator,
}: {
  readonly surface?: DeviceMenuSurface;
  readonly device: RemoteDirectoryDevice;
  readonly indicator?: RemoteAudience["scope"];
}) {
  const { t } = useTranslation();
  const mount = useSet(mountRemoteDeviceRename$);
  const Icon = indicator && sharingIcons[indicator];
  return (
    <DropdownMenuTrigger
      ref={mount}
      data-device-id={device.id}
      data-menu-surface={surface}
      render={
        <Button
          variant="quiet"
          size="icon-sm"
          highlightWhenOpen
          iconSize={surface === "sidebar" ? "md" : "sm"}
          className={cn(
            "shrink-0 pointer-coarse:size-11 pointer-coarse:before:inset-0",
            indicator && "group/device-menu",
            surface === "sidebar" && !indicator && SIDEBAR_MENU_REVEAL_CLASS,
          )}
          aria-description={
            indicator &&
            `${t(($) => {
              return $.remoteDevices.sharingScope;
            })} · ${sharingScopeLabel(indicator)}`
          }
          aria-label={t(
            ($) => {
              return $.remoteDevices.moreOptions;
            },
            { name: device.displayName },
          )}
        />
      }
    >
      {Icon ? (
        <>
          <Icon
            aria-hidden
            className="size-3.5! group-hover:hidden group-focus-visible/device-menu:hidden group-data-[popup-open]/device-menu:hidden"
          />
          <MoreHorizontal
            aria-hidden
            className="hidden group-hover:block group-focus-visible/device-menu:block group-data-[popup-open]/device-menu:block"
          />
        </>
      ) : (
        <MoreHorizontal aria-hidden />
      )}
    </DropdownMenuTrigger>
  );
}

function sharingScopeLabel(scope: RemoteAudience["scope"]) {
  return i18n.t(($) => {
    return scope === "private"
      ? $.remoteDevices.onlyMe
      : scope === "organization"
        ? $.remoteDevices.wholeOrganization
        : $.remoteDevices.specificMembers;
  });
}

function DeviceSharingScope({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  if (device.sharedWithMe || !device.sharing) {
    return null;
  }
  const { scope } = device.sharing;
  const Icon = sharingIcons[scope];
  const label = sharingScopeLabel(scope);
  const title = t(($) => {
    return $.remoteDevices.sharingScope;
  });
  return (
    <Popover>
      <PopoverTrigger
        openOnHover
        delay={200}
        render={
          <IconButton
            aria-label={`${device.displayName} · ${title} · ${label}`}
            className="relative -m-1 size-6 shrink-0 text-muted-foreground hover:text-foreground"
          />
        }
      >
        <Icon size={14} aria-hidden />
      </PopoverTrigger>
      <PopoverContent
        side="top"
        aria-label={title}
        className="w-auto rounded-md px-2 py-1 text-xs"
      >
        {label}
      </PopoverContent>
    </Popover>
  );
}

function ShareDeviceMenuItem({
  device,
  scope,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly scope: RemoteAudience["scope"];
}) {
  const { t } = useTranslation();
  const share = useSet(editSharing$);
  return (
    <DropdownMenuItem
      disabled={!device.sharing}
      onClick={() => {
        share(device);
      }}
    >
      <Users size={14} aria-hidden />
      {t(($) => {
        return $.remoteDevices.shareDevice;
      })}
      <span className="ml-auto pl-2 text-right text-xs text-muted-foreground">
        {sharingScopeLabel(scope)}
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

export function DeviceOptions({
  device,
  row,
  surface = "directory",
  onlineMap,
  live = true,
}: DeviceOptionsProps & {
  readonly surface?: DeviceMenuSurface;
  readonly onlineMap?: ReadonlyMap<string, boolean | null>;
  readonly live?: boolean;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const history = useDeviceHistoryItem(device);
  const scope = deviceMenuScope(device, surface);
  const hasActions =
    !device.sharedWithMe ||
    (surface !== "directory" && Boolean(device.services?.length));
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
        {surface === "directory" ? (
          <DeviceCardContent
            device={device}
            row={row}
            onlineMap={onlineMap}
            live={live}
          />
        ) : (
          <DeviceMenuTrigger
            device={device}
            surface={surface}
            indicator={surface === "sidebar" ? scope : undefined}
          />
        )}
        <DropdownMenuContent
          align="end"
          className="min-w-48 max-w-[var(--available-width)]"
        >
          {history}
          {hasActions && <DropdownMenuSeparator />}
          {surface !== "directory" && device.services && (
            <ServiceChoices device={device} />
          )}
          {scope && <ShareDeviceMenuItem device={device} scope={scope} />}
          {!device.sharedWithMe && (
            <>
              {scope && <DropdownMenuSeparator />}
              <DropdownMenuItem
                onClick={() => {
                  openRename(device.id, surface);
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
              detach(remove(device, signal), Reason.DomCallback);
            }}
          >
            {label}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
      <RenameRemoteDevice device={device} surface={surface} />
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
              detach(remove(device, signal), Reason.DomCallback);
            }}
          >
            {label}
          </Button>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function useViewerLink(deviceId: string) {
  const open = useSet(openDirectoryViewer$);
  return (type: "terminal" | "desktop", keywords?: string) => {
    const searchParams = new URLSearchParams({
      ...directoryParams,
      ...(keywords ? { keywords } : {}),
      pnl_type: "node",
      pnl_tool: type,
      pnl_deviceId: deviceId,
    });
    return {
      options: { searchParams },
      onClick(event: MouseEvent<HTMLAnchorElement>) {
        if (shouldHandleLinkClick(event)) {
          // A copied URL alone cannot grant input control.
          event.preventDefault();
          open(searchParams);
        }
      },
    };
  };
}

function useDeviceLinks(device: RemoteDirectoryDevice, time: number) {
  const { t } = useTranslation();
  const viewerLink = useViewerLink(device.id);
  const desktop = device.connections.find((item) => {
    return item.supportsRemoteDesktop;
  });
  const terminal = device.connections.find((item) => {
    return item.supportsTerminal;
  });
  const mac = useGet(thisMac$);
  const desktopLink = desktop &&
    getNodeCapabilities(device, desktop, time, mac).desktop && (
      <Link
        pathname="/computers"
        {...viewerLink("desktop")}
        className={buttonVariants({ variant: "outline", size: "sm" })}
      >
        {t(($) => {
          return $.remoteDesktop.title;
        })}
      </Link>
    );
  const terminalLink = terminal &&
    getNodeCapabilities(device, terminal, time, mac).terminal && (
      <Link
        pathname="/computers"
        {...viewerLink("terminal")}
        className={buttonVariants({ variant: "outline", size: "sm" })}
      >
        {t(($) => {
          return $.webTerminal.title;
        })}
      </Link>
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
  const links = useDeviceLinks(device, time);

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
        <DialogTitle className="min-w-0 break-words mac-window:select-text">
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
          {device.services && (
            <div className="grid gap-1.5">
              <span className="text-sm font-medium text-foreground">
                {t(($) => {
                  return $.remoteDevices.quickAccess;
                })}
              </span>
              <ServicePolicyControl device={device} />
            </div>
          )}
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

export function useDeviceOnline(
  paired: RemoteDeviceConnection | undefined,
  onlineMap?: ReadonlyMap<string, boolean | null>,
) {
  const fallback = useNodeOnline(
    paired?.presence !== undefined && onlineMap ? undefined : paired?.id,
  );
  if (paired && onlineMap && paired.presence !== undefined) {
    return paired.presence === null
      ? false
      : (onlineMap.get(paired.id) ?? null);
  }
  return fallback;
}

function useNodeOnline(deviceId?: string) {
  const computers = useLastLoadable(computers$);
  const computer =
    deviceId && computers.state === "hasData"
      ? computers.data.get(deviceId)
      : undefined;
  const online = useLastLoadable(computer?.online$ ?? noComputerOnline$);
  return online.state === "hasData" ? online.data : null;
}

function useNodeSignal(deviceId: string | undefined, name: string) {
  const online = useNodeOnline(deviceId);
  return {
    title: useComputerTitle(name, online),
    signal: online !== null && <ComputerPresenceBadge online={online} />,
  };
}

export function ProjectComputer({
  deviceId,
  title,
}: {
  readonly deviceId: string;
  readonly title: string;
}) {
  const badge = useNodeSignal(deviceId, title);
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
  title,
  lastSeen,
  children,
}: {
  readonly name: string;
  readonly guidance?: boolean;
  readonly title?: string;
  readonly lastSeen?: string | null;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const relative = useGet(relativeTimeFormat$);
  const date = useGet(monthDayTimeFormat$);
  return (
    <Dialog>
      <DialogTrigger
        aria-label={title}
        className="flex min-w-0 flex-1 items-center rounded-md text-left"
      >
        {children}
      </DialogTrigger>
      <DialogContent maxWidth="sm">
        <DialogHeader>
          <DialogTitle className="mac-window:select-text">{name}</DialogTitle>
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

function DevicePresence({
  online,
  sharedWithMe,
}: {
  readonly online: boolean | null;
  readonly sharedWithMe: boolean;
}) {
  const { t } = useTranslation();
  if (online === null) {
    return sharedWithMe ? (
      <span className="inline-flex items-center gap-1">
        <UsersRound size={13} aria-hidden />
        {t(($) => {
          return $.remoteDevices.sharedWithMe;
        })}
      </span>
    ) : null;
  }
  return (
    <span
      key={online ? "online" : "offline"}
      className="inline-flex items-center gap-1.5 motion-safe:animate-thinking-in"
    >
      <span
        aria-hidden
        className={cn(
          "size-1.5 rounded-full",
          online ? "bg-emerald-500" : "bg-muted-foreground/60",
        )}
      />
      {t(($) => {
        return online ? $.remoteDevices.online : $.remoteDevices.offline;
      })}
    </span>
  );
}

function DeviceAccessSummary({ row }: { readonly row: DeviceRow }) {
  const { t } = useTranslation();
  const Lock = row.allowed ? LockKeyholeOpen : LockKeyhole;
  return (
    <span className="inline-flex min-w-0 items-center gap-1">
      <Lock className="size-3 shrink-0" aria-hidden />
      <span className="sr-only">
        {t(($) => {
          return $.remoteDevices.agentAccess;
        })}{" "}
      </span>
      <span className="truncate">{row.summary}</span>
    </span>
  );
}

// Stretch the name action over the identity, keeping the sharing control
// beside it in the DOM so tapping the icon never opens a device.
export function DeviceListIdentity({
  device,
  connection: paired = device.connections[0],
  compact = false,
  row,
  online = null,
  renderName,
}: DeviceOptionsProps & {
  readonly connection?: RemoteDeviceConnection;
  readonly compact?: boolean;
  readonly online?: boolean | null;
  readonly renderName?: (name: ReactNode, title: string) => ReactNode;
}) {
  const Icon = paired?.kind === "android" ? Smartphone : Laptop;
  const title = useComputerTitle(device.displayName, online);
  const name = (
    <span
      className={cn(
        "flex min-w-0 items-center gap-1.5",
        renderName && "after:absolute after:inset-0",
      )}
    >
      <span title={device.displayName} className="truncate text-sm font-medium">
        {device.displayName}
      </span>
      {canOpenBrowserPanel(device, paired) && online !== false && (
        <ChevronRight
          aria-hidden
          className="size-3.5 shrink-0 text-muted-foreground"
        />
      )}
    </span>
  );
  return (
    <div className="flex min-w-0 flex-1 flex-col @lg:flex-row @lg:items-center">
      <div
        className={cn(
          "relative flex min-w-0 flex-1 items-center",
          compact ? "gap-2.5 py-1.5" : "gap-3 py-3",
          compact &&
            renderName &&
            "-mx-2 rounded-lg px-2 hover:bg-state-hover focus-within:bg-state-hover",
        )}
      >
        <span
          className={cn(
            "grid shrink-0 place-items-center bg-nested-fill text-muted-foreground",
            compact ? "size-8 rounded-lg" : "size-10 rounded-xl",
          )}
        >
          <Icon size={compact ? 16 : 20} aria-hidden />
        </span>
        <div className="grid min-w-0 grid-cols-1 gap-0.5">
          {renderName ? renderName(name, title) : name}
          <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-muted-foreground">
            <DevicePresence
              online={online}
              sharedWithMe={compact && !!device.sharedWithMe}
            />
            <span className="inline-flex min-w-0 items-center gap-2">
              <DeviceAccessSummary row={row} />
              <DeviceSharingScope device={device} />
            </span>
          </div>
        </div>
      </div>
      {!compact && device.software && (
        <div className="-mt-2 flex max-w-full flex-wrap items-center gap-1 pb-2 pl-13 @lg:mt-0 @lg:pb-0 @lg:px-2">
          <ComputerVersion device={device} online={!!online} />
        </div>
      )}
    </div>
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
      className="shrink-0"
      showTooltip
      aria-label={t(($) => {
        return $.chat.newChat;
      })}
      onClick={() => {
        detach(open(device, signal), Reason.DomCallback);
      }}
    >
      <MessageCircle aria-hidden />
    </Button>
  ) : null;
}

function DeviceCardContent({
  device,
  row,
  onlineMap,
  live = true,
}: DeviceOptionsProps & {
  readonly onlineMap?: ReadonlyMap<string, boolean | null>;
  readonly live?: boolean;
}) {
  const selected = useGet(remotePanel$);
  const paired = device.connections[0];
  const keywords = useGet(connectorsSearch$);
  const online = useDeviceOnline(live ? paired : undefined, onlineMap);
  const params = deviceLink().searchParams;
  if (keywords) {
    params.set("keywords", keywords);
  }
  if (paired) {
    params.set("pnl_type", "node");
    params.set("pnl_deviceId", device.id);
  }

  function renderName(name: ReactNode, title: string) {
    if (online === false) {
      return (
        <OfflineNode
          guidance
          title={title}
          name={device.displayName}
          lastSeen={paired?.lastSeenAt ?? undefined}
        >
          {name}
        </OfflineNode>
      );
    }
    return (
      <Link
        pathname="/computers"
        options={{ searchParams: params }}
        aria-current={paired.id === selected?.deviceId ? "true" : undefined}
        aria-label={title}
        className="flex min-w-0 items-center rounded-md focus-visible:outline focus-visible:outline-2 focus-visible:outline-ring"
      >
        {name}
      </Link>
    );
  }
  return (
    <>
      <DeviceListIdentity
        device={device}
        row={row}
        online={online}
        renderName={
          live && paired && canOpenBrowserPanel(device, paired)
            ? renderName
            : undefined
        }
      />
      {live && (
        <ComputerRowActions
          device={device}
          row={row}
          paired={paired}
          offline={online === false}
          keywords={keywords}
        />
      )}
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
  const viewerLink = useViewerLink(device.id);
  return (
    <>
      {(paired || device.services) && (
        // 44px of inset puts the New chat glyph (8px into the button) on the
        // name's 52px column: the 40px tile plus its 12px gap.
        <div className="col-span-full row-start-2 -mt-1 flex min-w-0 flex-wrap items-center gap-1 pb-3 pl-11 pointer-coarse:mt-0 @xl:col-span-1 @xl:col-start-2 @xl:row-start-1 @xl:mt-0 @xl:flex-nowrap @xl:pb-0 @xl:pl-0 pointer-coarse:[&_:is(button,a)]:size-11 pointer-coarse:[&_:is(button,a)]:before:inset-0">
          <DeviceChatButton device={device} />
          <div className="flex gap-1 empty:hidden @xl:grid @xl:w-26 @xl:pointer-coarse:w-35 @xl:grid-cols-3 @xl:empty:grid">
            {paired && (
              <NodeActions
                device={device}
                connection={paired}
                time={row.time}
                agentSessions={
                  <AgentSessionMenu device={device} offline={offline} />
                }
              >
                {(tab, Icon, label) => {
                  if (offline) {
                    return null;
                  }
                  return (
                    <TooltipProvider key={tab} delay={200}>
                      <Tooltip>
                        <TooltipTrigger
                          render={
                            <Link
                              pathname="/computers"
                              {...viewerLink(tab, keywords)}
                              aria-label={label}
                              className={buttonVariants({
                                variant: "quiet",
                                size: "icon-sm",
                                className:
                                  tab === "desktop"
                                    ? "@xl:col-start-3"
                                    : "@xl:col-start-1",
                              })}
                            >
                              <Icon aria-hidden />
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
            <span
              aria-hidden
              className="hidden @xl:block @xl:w-8 @xl:pointer-coarse:w-11"
            />
          )}
        </div>
      )}
      <div className="col-start-2 row-start-1 flex @xl:col-start-3 @xl:w-8 @xl:pointer-coarse:w-11">
        <DeviceMenuTrigger device={device} />
      </div>
    </>
  );
}

export function useDeviceRow(
  device: RemoteDirectoryDevice,
  time: number,
): DeviceRow {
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
  return { allowed, summary, time };
}

function DeviceEntry({
  device,
  time,
  onlineMap,
  live = true,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly time: number;
  readonly onlineMap?: ReadonlyMap<string, boolean | null>;
  readonly live?: boolean;
}) {
  const row = useDeviceRow(device, time);
  return (
    <div
      className={cn(
        // Bleeds 8px past the section inset so the tile and name sit on
        // the heading's line and the hover fill keeps an even margin.
        "-mx-2 grid min-w-0 grid-cols-[minmax(0,1fr)_auto] items-center gap-x-1 px-2 text-foreground transition-colors hover:bg-state-hover has-[a[aria-current=true]]:bg-state-selected @xl:grid-cols-[minmax(0,1fr)_auto_auto]",
        computerRowRadius,
      )}
    >
      <DeviceOptions
        device={device}
        row={row}
        onlineMap={onlineMap}
        live={live}
      />
    </div>
  );
}

function DeviceGroupList({
  items,
  received,
  searching,
  children,
}: {
  readonly items: readonly RemoteDirectoryDevice[];
  readonly received: boolean;
  readonly searching?: boolean;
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
  return <div className="min-w-0">{items.map(children)}</div>;
}

export function DeviceDirectoryActions() {
  const catalog = useLastLoadable(computerCatalog$);
  if (catalog.state === "hasData" && !catalog.data.length) {
    return null;
  }
  return <DeviceActions />;
}

function DeviceActions() {
  return (
    <div className="flex shrink-0 items-center gap-2">
      <RemoteGuideButton />
      <AddNodeDialog />
    </div>
  );
}

export function ComputerGroups({
  mine,
  shared,
  sharedLoading = false,
  sharedError = false,
  ownedError = false,
  renderOwned,
  renderShared,
  surface,
  searching = false,
}: {
  readonly mine: readonly RemoteDirectoryDevice[];
  readonly shared: readonly RemoteDirectoryDevice[];
  readonly sharedLoading?: boolean;
  readonly sharedError?: boolean;
  readonly ownedError?: boolean;
  readonly renderOwned: (device: RemoteDirectoryDevice) => ReactNode;
  readonly renderShared: (device: RemoteDirectoryDevice) => ReactNode;
  readonly surface: "directory" | "panel";
  readonly searching?: boolean;
}) {
  const { t } = useTranslation();
  const groups = [
    {
      value: "mine",
      items: mine,
      title: t(($) => {
        return $.computers.mine;
      }),
    },
    {
      value: "shared",
      items: shared,
      title: t(($) => {
        return $.remoteDevices.sharedWithMe;
      }),
    },
  ];
  // A search with results in just one tab should reveal those devices immediately.
  const onlyMatch =
    searching && !sharedLoading && (!mine.length || !shared.length);
  const initial = onlyMatch && !mine.length ? "shared" : "mine";
  return (
    <Tabs
      key={onlyMatch ? initial : "both"}
      defaultValue={initial}
      className={
        surface === "directory"
          ? computerSectionClassName
          : "@container grid min-w-0 grid-cols-1 gap-3"
      }
    >
      <TabsList
        variant="plain"
        indicator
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
              disabled={searching && !items.length}
              className="h-auto min-h-8 min-w-0 shrink px-2 py-1 text-[13px] whitespace-normal @lg:px-3 @lg:text-sm"
            >
              {title}
              {value === "shared" && sharedLoading ? null : (
                <span className="text-xs tabular-nums">{items.length}</span>
              )}
            </TabsTrigger>
          );
        })}
      </TabsList>
      <TabsContent value="mine" className="min-w-0">
        <DeviceGroupList items={mine} received={false} searching={searching}>
          {renderOwned}
        </DeviceGroupList>
        {ownedError && <RemoteDeviceLoadError />}
      </TabsContent>
      <TabsContent value="shared" className="min-w-0">
        {sharedLoading ? (
          <Skeleton className="h-24 w-full rounded-surface" />
        ) : sharedError ? (
          <RemoteDeviceLoadError />
        ) : (
          <DeviceGroupList items={shared} received searching={searching}>
            {renderShared}
          </DeviceGroupList>
        )}
      </TabsContent>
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

function isClientAuthError(error: unknown) {
  return error instanceof ApiError && error.status >= 400 && error.status < 500;
}

export function useSplitComputerLists(term: string) {
  const savedRows = useGet(ownedComputerRows$);
  const ownedLoad = useLoadable(ownedLiveById$);
  const ownedLive = useLastResolved(ownedLiveById$);
  const sharedLoad = useLoadable(sharedDevices$);
  const sharedList = useLastResolved(sharedDevices$) ?? [];
  const ownedAuthError =
    ownedLoad.state === "hasError" && isClientAuthError(ownedLoad.error);
  const ownedDevices = ownedAuthError
    ? []
    : ownedLive
      ? savedRows.flatMap((row) => {
          const device = ownedLive.get(row.id);
          return device ? [device] : [];
        })
      : savedRows.map(pendingOwnedDevice);
  const visibleOwned = ownedDevices.filter((device) => {
    return matchesRemoteDevice(device, term);
  });
  const visibleShared = sharedList.filter((device) => {
    return matchesRemoteDevice(device, term);
  });
  const ownedLoading =
    ownedLoad.state === "loading" && !ownedLive && !savedRows.length;
  const sharedLoading = sharedLoad.state === "loading" && !sharedList.length;
  const hasOwnedFallbackError =
    ownedLoad.state === "hasError" && !ownedAuthError && savedRows.length > 0;
  return {
    ownedLive,
    ownedLoad,
    sharedLoad,
    sharedList,
    ownedDevices,
    visibleOwned,
    visibleShared,
    ownedLoading,
    sharedLoading,
    hasOwnedFallbackError,
  };
}

export function RemoteDeviceDirectory() {
  const unified = useGet(workspaceModeEnabled$);
  const { t } = useTranslation();
  const mountPresence = useSet(computersPagePresence.mountRef$);
  const onlineMap = useGet(computersPagePresence.onlineMap$);
  const search = useGet(connectorsSearch$);
  const term = search.trim().toLocaleLowerCase();
  const time = useDeviceAccessTime();
  const {
    ownedLive,
    ownedLoad,
    sharedLoad,
    sharedList,
    ownedDevices,
    visibleOwned,
    visibleShared,
    ownedLoading,
    sharedLoading,
    hasOwnedFallbackError,
  } = useSplitComputerLists(term);
  const totalCount = ownedDevices.length + sharedList.length;
  const visibleCount = visibleOwned.length + visibleShared.length;
  const showHardError =
    ownedLoad.state === "hasError" &&
    !hasOwnedFallbackError &&
    !sharedList.length;
  const showGroups = visibleCount > 0 || !term || sharedLoading;
  return (
    <section
      ref={mountPresence}
      className="grid gap-4"
      aria-label={t(($) => {
        return $.remoteDevices.title;
      })}
    >
      {!unified && <RemoteSharingDialog />}
      {ownedLoading && sharedLoading ? (
        <Skeleton className="w-full h-40 rounded-surface" />
      ) : showHardError ? (
        <RemoteDeviceLoadError />
      ) : !ownedLoading && !sharedLoading && totalCount === 0 ? (
        <ConnectFirstDevice />
      ) : showGroups ? (
        <ComputerGroups
          mine={visibleOwned}
          shared={visibleShared}
          sharedLoading={sharedLoading}
          sharedError={sharedLoad.state === "hasError"}
          ownedError={hasOwnedFallbackError}
          surface="directory"
          searching={!!term}
          renderOwned={(device) => {
            return (
              <DeviceEntry
                key={device.id}
                device={device}
                time={time}
                onlineMap={onlineMap}
                live={ownedLive?.has(device.id) ?? false}
              />
            );
          }}
          renderShared={(device) => {
            return <DeviceEntry key={device.id} device={device} time={time} />;
          }}
        />
      ) : (
        <p
          role="status"
          className="rounded-xl border border-dashed border-divider px-4 py-8 text-center text-sm text-muted-foreground"
        >
          {t(($) => {
            return totalCount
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

export function RemoteAccessDialogs({
  directoryFocusId = "remote-directory-add",
}: {
  readonly directoryFocusId?: string;
}) {
  const session = useGet(authenticatedSessionKey$);

  const resource = useGet(remoteResource$);
  const deviceId = useGet(selectedRemoteDeviceId$);
  if (deviceId) {
    return (
      <DialogFlow
        key={session}
        maxWidth="xl"
        height={600}
        finalFocus={() => {
          return (
            document.getElementById(`remote-device-${deviceId}`) ??
            document.getElementById(directoryFocusId)
          );
        }}
      >
        <SelectedRemoteDevice connection={resource} />
      </DialogFlow>
    );
  }
  return null;
}

function SelectedRemoteDevice({
  connection,
}: {
  readonly connection?: PairedConnection;
}) {
  const { t } = useTranslation();
  const time = useDeviceAccessTime();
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
        <RemoteDeviceDetails key={device.id} device={device} time={time} />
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
