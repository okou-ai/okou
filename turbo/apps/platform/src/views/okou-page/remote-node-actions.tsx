import type {
  RemoteDeviceConnection,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { useLastResolved } from "ccstate-react";
import { Monitor, SquareTerminal, type LucideIcon } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { deviceAccessAllowed } from "../../signals/remote-devices.ts";
import { terminalEnabled$ } from "../../signals/remote-terminal.ts";

export function useNodeCapabilities(
  device: RemoteDeviceDirectoryItem | undefined,
  connection: RemoteDeviceConnection | undefined,
  time: number,
) {
  const enabled = useLastResolved(terminalEnabled$);
  return {
    terminal: enabled && connection?.supportsTerminal,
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
  const { terminal, desktop } = useNodeCapabilities(device, connection, time);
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
