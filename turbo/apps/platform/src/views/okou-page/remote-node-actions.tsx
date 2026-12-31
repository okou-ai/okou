import { useGet } from "ccstate-react";
import type { DesktopComputer } from "../../lib/desktop-chat.ts";
import { canOpenViewer, thisMac$ } from "../../signals/desktop-computer.ts";
import type {
  RemoteDeviceConnection,
  RemoteDirectoryDevice,
} from "@okouai/api-contracts/contracts/remote-devices";
import { Monitor, SquareTerminal, type LucideIcon } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { deviceAccessAllowed } from "../../signals/remote-devices.ts";

export function getNodeCapabilities(
  device: RemoteDirectoryDevice | undefined,
  connection: RemoteDeviceConnection | undefined,
  time: number,
  mac: DesktopComputer | null | undefined,
) {
  if (
    mac !== undefined &&
    (!device?.supportsTunnelV3 || !device.serviceSessions)
  ) {
    return { terminal: false, desktop: false };
  }
  return {
    terminal:
      connection?.supportsTerminal &&
      canOpenViewer(mac, "terminal", connection.id),
    desktop:
      connection?.supportsRemoteDesktop &&
      canOpenViewer(mac, "desktop", connection.id) &&
      device &&
      (device.ownerAccess || deviceAccessAllowed(device, time, "desktop")),
  };
}

export function NodeActions({
  device,
  connection,
  time,
  agentSessions,
  children,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly connection: RemoteDeviceConnection;
  readonly time: number;
  readonly agentSessions?: ReactNode;
  readonly children: (
    tab: "terminal" | "desktop",
    icon: LucideIcon,
    label: string,
  ) => ReactNode;
}) {
  const { t } = useTranslation();
  const { terminal, desktop } = getNodeCapabilities(
    device,
    connection,
    time,
    useGet(thisMac$),
  );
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
      {agentSessions}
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
