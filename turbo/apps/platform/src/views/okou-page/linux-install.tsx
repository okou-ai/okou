import { SquareTerminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  LinuxInstallCommand,
  LinuxInstallControl,
} from "./app-install-controls.tsx";

export function LinuxInstall() {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 gap-2">
      <div className="flex flex-wrap items-center gap-2">
        <SquareTerminal size={18} aria-hidden />
        <h3 className="mr-auto text-sm font-medium">
          {t(($) => {
            return $.remoteDevices.linux;
          })}
        </h3>
        <LinuxInstallControl />
      </div>
      <LinuxInstallCommand />
    </div>
  );
}
