import type {
  RemoteDeviceConnection,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { Monitor, SquareTerminal, type LucideIcon } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { deviceAccessAllowed } from "../../signals/remote-devices.ts";

export function getNodeCapabilities(
  device: RemoteDeviceDirectoryItem | undefined,
  connection: RemoteDeviceConnection | undefined,
  time: number,
) {
  return {
    terminal: connection?.supportsTerminal,
    desktop:
      connection?.supportsRemoteDesktop &&
      device &&
      (device.ownerAccess || deviceAccessAllowed(device, time, "desktop")),
  };
}

export function NodeActions({
  device,
  connection,
  time,
  children,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly connection: RemoteDeviceConnection;
  readonly time: number;
  readonly children: (
    tab: "terminal" | "desktop",
    icon: LucideIcon,
    label: string,
  ) => ReactNode;
}) {
  const { t } = useTranslation();
  const { terminal, desktop } = getNodeCapabilities(device, connection, time);
  return (
    <>
      {terminal &&
        children(
          "terminal",
          SquareTerminal,
          t(($) => {
            return $.webTerminal.title;
          }),
        )}
      {desktop &&
        children(
          "desktop",
          Monitor,
          t(($) => {
            return $.remoteDesktop.title;
          }),
        )}
    </>
  );
}
