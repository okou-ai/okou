import { Laptop } from "lucide-react";
import { useTranslation } from "react-i18next";
import { MacInstallControl } from "./app-install-controls.tsx";
import { LinuxInstall } from "./linux-install.tsx";
import { computerUseInstallIllustrationImg } from "./platform-assets.ts";

export function ComputerInstallOptions() {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 gap-4">
      <figure className="flex justify-center rounded-xl bg-muted p-4">
        <img
          src={computerUseInstallIllustrationImg}
          alt=""
          width={216}
          height={132}
          className="h-32 w-auto object-contain"
        />
      </figure>
      <div className="flex flex-wrap items-center gap-2">
        <Laptop size={18} aria-hidden />
        <h3 className="mr-auto text-sm font-medium">
          {t(($) => {
            return $.remoteDevices.mac;
          })}
        </h3>
        <MacInstallControl />
      </div>
      <div className="border-t border-divider pt-4">
        <LinuxInstall />
      </div>
    </div>
  );
}
