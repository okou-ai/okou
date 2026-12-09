import type { RemoteDeviceConnection } from "@okouai/api-contracts/contracts/remote-devices";
import { Button, DropdownMenuItem, DropdownMenuSeparator } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { Pencil, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  RemoteActionsMenu,
  RemoteDeleteMenuItem,
} from "./remote-actions-menu.tsx";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  openDeviceConnectionAction$,
  sshCloudflareConfigId,
  type RemoteConnectionEditor,
} from "../../signals/remote-resource-detail.ts";
import { openSshDialog$, sshConnections$ } from "../../signals/ssh.ts";
import { openVncDialog$, vncConnections$ } from "../../signals/vnc.ts";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { detach, Reason } from "../../signals/utils.ts";

function DeviceConnectionMenuItems({
  connectionId,
  kind,
}: {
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

export function RemoteDeviceConnectionActions({
  connection,
}: {
  readonly connection: RemoteDeviceConnection;
}) {
  const { kind, id, displayName } = connection;
  if (kind !== "ssh" && kind !== "vnc") {
    return null;
  }
  return (
    <RemoteActionsMenu
      name={displayName}
      id={`remote-connection-options-${kind}-${id}`}
    >
      <DeviceConnectionMenuItems connectionId={id} kind={kind} />
    </RemoteActionsMenu>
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
  const ssh = useSet(openSshDialog$);
  const vnc = useSet(openVncDialog$);
  const signal = useGet(pageSignal$);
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
  const ssh = useSet(openSshDialog$);
  const vnc = useSet(openVncDialog$);
  const signal = useGet(pageSignal$);
  const { kind, connection } = resource;
  return (
    <RemoteActionsMenu
      name={connection.displayName}
      id={`remote-resource-options-${kind}-${connection.id}`}
    >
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
    </RemoteActionsMenu>
  );
}
