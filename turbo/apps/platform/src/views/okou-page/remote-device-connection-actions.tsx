import type {
  RemoteDeviceDirectoryItem,
  RemoteDeviceConnection,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogBody,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  DropdownMenuItem,
  DropdownMenuSeparator,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useGet, useSet, useLoadable, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowRightLeft, Pencil, Trash2 } from "lucide-react";
import type { FormEvent, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  RemoteActionsMenu,
  RemoteDeleteMenuItem,
} from "./remote-actions-menu.tsx";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";
import { now } from "../../lib/time.ts";
import { durationUnitFormats$ } from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { permissionGrantExpiryText } from "../../signals/permission-allow/permission-grant-expiration.ts";
import {
  deviceAccessAllowed,
  composerRemoteDeviceClock$,
  moveRemoteDeviceConnection$,
  remoteDeviceDirectory$,
} from "../../signals/remote-devices.ts";
import {
  openDeviceConnectionAction$,
  sshCloudflareConfigId,
  type RemoteConnectionEditor,
} from "../../signals/remote-resource-detail.ts";
import { openSshDialog$, sshConnections$ } from "../../signals/ssh.ts";
import { openVncDialog$, vncConnections$ } from "../../signals/vnc.ts";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { detach, Reason, onDomEventFn } from "../../signals/utils.ts";

function DeviceConnectionMenuItems({
  children,
  connectionId,
  kind,
}: {
  readonly children: ReactNode;
  readonly connectionId: string;
  readonly kind: "ssh" | "vnc";
}) {
  const { t } = useTranslation();
  const ssh = useLoadable(sshConnections$);
  const vnc = useLoadable(vncConnections$);
  const configs = useLoadable(cloudflareAccessConfigs$);
  const open = useSet(openDeviceConnectionAction$);
  const sshHost =
    kind === "ssh" && ssh.state === "hasData"
      ? ssh.data?.find((c) => {
          return c.id === connectionId;
        })
      : null;
  const vncHost =
    kind === "vnc" && vnc.state === "hasData"
      ? vnc.data?.find((c) => {
          return c.id === connectionId;
        })
      : null;
  const resource: RemoteConnectionEditor | null = sshHost
    ? { kind: "ssh", connection: sshHost }
    : vncHost
      ? { kind: "vnc", connection: vncHost }
      : null;
  const unavailable =
    !resource ||
    (sshHost &&
      sshCloudflareConfigId(sshHost) &&
      (configs.state !== "hasData" || configs.data === null));
  return (
    <>
      <DropdownMenuItem
        aria-label={t(($) => {
          return $.remoteControlSetup.editConnection;
        })}
        disabled={!!unavailable}
        onClick={() => {
          if (resource) {
            open(resource, "edit");
          }
        }}
      >
        <Pencil size={14} aria-hidden />
        {t(($) => {
          return $.connectors.actions.edit;
        })}
      </DropdownMenuItem>
      {children}
      <DropdownMenuSeparator />
      <RemoteDeleteMenuItem
        disabled={!!unavailable}
        label={t(($) => {
          return $.remoteControlSetup.deleteConnection;
        })}
        onClick={() => {
          if (resource) {
            open(resource, "delete");
          }
        }}
      />
    </>
  );
}
interface ConnectionDeviceProps {
  readonly device: RemoteDeviceDirectoryItem;
  readonly connection: RemoteDeviceConnection;
  readonly destinations: readonly RemoteDeviceDirectoryItem[];
}
function MoveConnectionForm({
  device,
  connection,
  destinations,
  busy,
  failed,
  onMove,
}: ConnectionDeviceProps & {
  readonly busy: boolean;
  readonly failed: boolean;
  readonly onMove: (target: string) => Promise<void>;
}) {
  const { t } = useTranslation();
  const durationUnits = useGet(durationUnitFormats$);
  useGet(composerRemoteDeviceClock$);
  const time = now();
  const title = t(
    ($) => {
      return $.remoteDevices.moveConnection;
    },
    { connection: connection.displayName },
  );
  const items = destinations.map((dest) => {
    const status = deviceAccessAllowed(dest, time)
      ? (permissionGrantExpiryText(dest.accessExpiresAt, time, durationUnits) ??
        t(($) => {
          return $.connectors.permissions.always;
        }))
      : t(($) => {
          return $.remoteDevices.off;
        });
    return { value: dest.id, label: `${dest.displayName} · ${status}` };
  });
  return (
    <>
      <DialogHeader className="shrink-0">
        <DialogTitle>{title}</DialogTitle>
        <DialogDescription>
          {t(
            ($) => {
              return $.remoteDevices.moveHelp;
            },
            { device: device.displayName },
          )}
        </DialogDescription>
      </DialogHeader>
      <form
        className="flex min-h-0 flex-1 flex-col gap-4"
        onSubmit={onDomEventFn(async (event: FormEvent<HTMLFormElement>) => {
          event.preventDefault();
          const target = new FormData(event.currentTarget).get("destination");
          if (
            !busy &&
            typeof target === "string" &&
            destinations.some((item) => {
              return item.id === target;
            })
          ) {
            await onMove(target);
          }
        })}
      >
        <DialogBody className="grid content-start gap-4">
          <div className="grid gap-2 text-sm font-medium">
            <label
              htmlFor="move-connection-destination"
              className="text-sm font-medium text-foreground"
            >
              {t(($) => {
                return $.remoteDevices.destination;
              })}
            </label>
            <Select
              name="destination"
              items={items}
              defaultValue={items[0]?.value}
              disabled={busy}
              required
            >
              <SelectTrigger id="move-connection-destination">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                {items.map((item) => {
                  return (
                    <SelectItem key={item.value} value={item.value}>
                      {item.label}
                    </SelectItem>
                  );
                })}
              </SelectContent>
            </Select>
          </div>
          {failed && (
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.remoteDevices.saveFailed;
              })}
            </p>
          )}
        </DialogBody>
        <RemoteDialogFooter>
          <DialogClose render={<RemoteCancelButton disabled={busy} />} />
          <Button type="submit" pending={busy} disabled={!destinations.length}>
            {t(($) => {
              return $.remoteDevices.move;
            })}
          </Button>
        </RemoteDialogFooter>
      </form>
    </>
  );
}

function ConnectionMenu({
  name,
  triggerId,
  moveFrom,
  children,
}: {
  readonly name: string;
  readonly triggerId: string;
  readonly moveFrom?: ConnectionDeviceProps;
  readonly children?: (moveItem: ReactNode) => ReactNode;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [moving, move] = useLoadableSet(moveRemoteDeviceConnection$);
  const busy = moving.state === "loading";
  const canMove = moveFrom && moveFrom.destinations.length > 0;
  if (!canMove && !children) {
    return null;
  }
  const moveItem = canMove ? (
    <DialogTrigger
      nativeButton={false}
      role="menuitem"
      render={<DropdownMenuItem />}
    >
      <ArrowRightLeft size={14} aria-hidden />
      {t(($) => {
        return $.remoteDevices.moveToDevice;
      })}
      …
    </DialogTrigger>
  ) : null;
  return (
    <Dialog
      onOpenChange={(open, details) => {
        if (!open && busy) {
          details.cancel();
        }
      }}
    >
      <RemoteActionsMenu name={name} id={triggerId}>
        {children ? children(moveItem) : moveItem}
      </RemoteActionsMenu>
      {canMove && (
        <DialogContent
          maxWidth="md"
          scrollable={false}
          contentClassName="flex flex-col"
          finalFocus={() => {
            return document.getElementById(triggerId);
          }}
        >
          <MoveConnectionForm
            {...moveFrom}
            busy={busy}
            failed={moving.state === "hasError"}
            onMove={(target) => {
              return move(
                moveFrom.connection,
                moveFrom.device.id,
                target,
                signal,
              );
            }}
          />
        </DialogContent>
      )}
    </Dialog>
  );
}

export function RemoteDeviceConnectionActions(props: ConnectionDeviceProps) {
  const { kind, id, displayName } = props.connection;
  return (
    <ConnectionMenu
      name={displayName}
      triggerId={`remote-connection-options-${kind}-${id}`}
      moveFrom={props}
    >
      {kind === "ssh" || kind === "vnc"
        ? (moveItem) => {
            return (
              <DeviceConnectionMenuItems connectionId={id} kind={kind}>
                {moveItem}
              </DeviceConnectionMenuItems>
            );
          }
        : undefined}
    </ConnectionMenu>
  );
}

function MoveConnectionButton({
  moveFrom,
  disabled,
}: {
  readonly moveFrom: ConnectionDeviceProps;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [moving, move] = useLoadableSet(moveRemoteDeviceConnection$);
  const busy = moving.state === "loading";
  if (moveFrom.destinations.length === 0) {
    return null;
  }
  return (
    <Dialog
      onOpenChange={(open, details) => {
        if (!open && busy) {
          details.cancel();
        }
      }}
    >
      <DialogTrigger
        disabled={disabled}
        render={
          <Button
            type="button"
            variant="quiet"
            size="sm"
            className="px-2 text-muted-foreground hover:text-foreground"
            disabled={disabled}
          />
        }
      >
        <ArrowRightLeft size={14} aria-hidden />
        {t(($) => {
          return $.remoteDevices.moveToDevice;
        })}
        …
      </DialogTrigger>
      <DialogContent
        maxWidth="md"
        scrollable={false}
        contentClassName="flex flex-col"
      >
        <MoveConnectionForm
          {...moveFrom}
          busy={busy}
          failed={moving.state === "hasError"}
          onMove={(target) => {
            return move(
              moveFrom.connection,
              moveFrom.device.id,
              target,
              signal,
            );
          }}
        />
      </DialogContent>
    </Dialog>
  );
}

export function RemoteConnectionFooterActions({
  resource,
  disabled = false,
}: {
  readonly resource: RemoteConnectionEditor;
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const devices = useLastResolved(remoteDeviceDirectory$);
  const ssh = useSet(openSshDialog$);
  const vnc = useSet(openVncDialog$);
  const signal = useGet(pageSignal$);
  const { kind, connection } = resource;
  const owner = devices?.find((d) => {
    return d.connections.some((c) => {
      return c.kind === kind && c.id === connection.id;
    });
  });
  const deviceConnection = owner?.connections.find((c) => {
    return c.kind === kind && c.id === connection.id;
  });
  const moveFrom =
    owner && devices && deviceConnection
      ? {
          device: owner,
          connection: deviceConnection,
          destinations: devices.filter((d) => {
            return d.id !== owner.id;
          }),
        }
      : undefined;
  return (
    <div className="mr-auto -ml-2 flex flex-wrap items-center gap-1">
      <Button
        type="button"
        variant="quiet"
        size="sm"
        disabled={disabled}
        className="px-2 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
        onClick={() => {
          detach(
            resource.kind === "ssh"
              ? ssh("delete", resource.connection, signal)
              : vnc("delete", resource.connection, signal),
            Reason.DomCallback,
          );
        }}
      >
        <Trash2 size={14} aria-hidden />
        {t(($) => {
          return $.remoteControlSetup.deleteConnection;
        })}
      </Button>
      {moveFrom && (
        <MoveConnectionButton moveFrom={moveFrom} disabled={disabled} />
      )}
    </div>
  );
}

export function RemoteResourceConnectionMenu({
  resource,
  disabled = false,
}: {
  readonly resource: RemoteConnectionEditor;
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const devices = useLastResolved(remoteDeviceDirectory$);
  const ssh = useSet(openSshDialog$);
  const vnc = useSet(openVncDialog$);
  const signal = useGet(pageSignal$);
  const { kind, connection } = resource;
  const owner = devices?.find((d) => {
    return d.connections.some((c) => {
      return c.kind === kind && c.id === connection.id;
    });
  });
  const deviceConnection = owner?.connections.find((c) => {
    return c.kind === kind && c.id === connection.id;
  });
  return (
    <ConnectionMenu
      name={connection.displayName}
      triggerId={`remote-resource-options-${kind}-${connection.id}`}
      moveFrom={
        owner && devices && deviceConnection
          ? {
              device: owner,
              connection: deviceConnection,
              destinations: devices.filter((d) => {
                return d.id !== owner.id;
              }),
            }
          : undefined
      }
    >
      {(moveItem) => {
        return (
          <>
            {moveItem}
            {moveItem && <DropdownMenuSeparator />}
            <RemoteDeleteMenuItem
              label={t(($) => {
                return $.remoteControlSetup.deleteConnection;
              })}
              disabled={disabled}
              onClick={() => {
                detach(
                  resource.kind === "ssh"
                    ? ssh("delete", resource.connection, signal)
                    : vnc("delete", resource.connection, signal),
                  Reason.DomCallback,
                );
              }}
            />
          </>
        );
      }}
    </ConnectionMenu>
  );
}
