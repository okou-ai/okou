import type {
  RemoteDeviceDirectoryItem,
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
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
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  IconButton,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useGet, useSet, useLoadable, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowRightLeft, MoreHorizontal, Pencil, Trash2 } from "lucide-react";
import type { FormEvent, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { RemoteBackButton, RemoteDialogFooter } from "./remote-form-footer.tsx";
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
import { sshConnections$ } from "../../signals/ssh.ts";
import { vncConnections$ } from "../../signals/vnc.ts";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { onDomEventFn } from "../../signals/utils.ts";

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
        disabled={!!unavailable}
        onClick={() => {
          if (resource) {
            open(resource, "edit");
          }
        }}
      >
        <Pencil size={14} aria-hidden />
        {t(($) => {
          return $.remoteControlSetup.editConnection;
        })}
      </DropdownMenuItem>
      {children}
      <DropdownMenuItem
        disabled={!!unavailable}
        className="text-destructive focus:text-destructive"
        onClick={() => {
          if (resource) {
            open(resource, "delete");
          }
        }}
      >
        <Trash2 size={14} aria-hidden />
        {t(($) => {
          return $.remoteControlSetup.deleteConnection;
        })}
      </DropdownMenuItem>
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
            <label htmlFor="move-connection-destination">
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
          <DialogClose render={<RemoteBackButton disabled={busy} />} />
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

export function RemoteDeviceConnectionActions({
  device,
  connection,
  destinations,
  inMenu = false,
}: ConnectionDeviceProps & {
  readonly inMenu?: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [moving, move] = useLoadableSet(moveRemoteDeviceConnection$);
  const busy = moving.state === "loading";
  const kind = connection.kind;
  const editable = kind === "ssh" || kind === "vnc";
  if (!destinations.length && !(inMenu && editable)) {
    return null;
  }
  const triggerId = `remote-connection-options-${connection.kind}-${connection.id}`;
  const moveLabel = t(($) => {
    return $.remoteDevices.move;
  });
  const moveItem =
    destinations.length > 0 ? (
      <DialogTrigger
        nativeButton={false}
        role="menuitem"
        render={<DropdownMenuItem />}
      >
        <ArrowRightLeft size={14} aria-hidden />
        {moveLabel}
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
      {inMenu ? (
        <DropdownMenu>
          <DropdownMenuTrigger
            id={triggerId}
            render={
              <IconButton
                className="size-7"
                aria-label={t(
                  ($) => {
                    return $.remoteDevices.moreOptions;
                  },
                  { name: connection.displayName },
                )}
              />
            }
          >
            <MoreHorizontal size={16} aria-hidden />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end">
            {editable ? (
              <DeviceConnectionMenuItems
                connectionId={connection.id}
                kind={kind}
              >
                {moveItem}
              </DeviceConnectionMenuItems>
            ) : (
              moveItem
            )}
          </DropdownMenuContent>
        </DropdownMenu>
      ) : (
        <DialogTrigger
          render={
            <Button
              size="sm"
              variant="outline"
              className="self-end max-sm:px-2"
            />
          }
        >
          <ArrowRightLeft size={14} aria-hidden />
          {moveLabel}
        </DialogTrigger>
      )}
      <DialogContent
        maxWidth="md"
        scrollable={false}
        contentClassName="flex flex-col"
        finalFocus={
          inMenu
            ? () => {
                return document.getElementById(triggerId);
              }
            : undefined
        }
      >
        <MoveConnectionForm
          device={device}
          connection={connection}
          destinations={destinations}
          busy={busy}
          failed={moving.state === "hasError"}
          onMove={(target) => {
            return move(connection, device.id, target, signal);
          }}
        />
      </DialogContent>
    </Dialog>
  );
}

export function RemoteResourceMove({
  connectionId,
  kind,
}: {
  readonly connectionId: string;
  readonly kind: RemoteDeviceConnectionKind;
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const owner = devices?.find((device) => {
    return device.connections.some((c) => {
      return c.kind === kind && c.id === connectionId;
    });
  });
  const connection = owner?.connections.find((c) => {
    return c.kind === kind && c.id === connectionId;
  });
  return owner && connection && devices ? (
    <RemoteDeviceConnectionActions
      device={owner}
      connection={connection}
      destinations={devices.filter((d) => {
        return d.id !== owner.id;
      })}
    />
  ) : null;
}
