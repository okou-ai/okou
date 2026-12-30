import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { useTranslation } from "react-i18next";
import { now } from "../../lib/time.ts";
import { ComputerVersion } from "./computer-version.tsx";
import {
  DeviceOptions,
  RemoteDevicePolicyControl,
  useDeviceHost,
  useDeviceRow,
} from "./remote-device-directory.tsx";

export function WorkspaceDeviceControls({
  device,
  connection,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly connection?: RemoteDeviceConnection;
}) {
  const { t } = useTranslation();
  const row = useDeviceRow(device, now());
  const host = useDeviceHost(connection);
  const online = host?.status === "online";
  return (
    <div className="flex min-w-0 flex-wrap items-center gap-2">
      {online && (
        <span className="text-sm text-muted-foreground">
          {t(($) => {
            return $.remoteDevices.online;
          })}
        </span>
      )}
      {device.software && <ComputerVersion device={device} online={online} />}
      <div className="ml-auto flex min-w-0 items-center gap-1">
        <RemoteDevicePolicyControl device={device} enabled={row.allowed} />
        <DeviceOptions device={device} row={row} surface="panel" />
      </div>
    </div>
  );
}
