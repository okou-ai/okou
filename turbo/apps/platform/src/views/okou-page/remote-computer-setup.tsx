import { LoadingSkeleton } from "../components/loading-skeleton.tsx";
import { useGet, useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Network } from "lucide-react";
import { LoadErrorRow } from "@okouai/ui";
import {
  remoteSetup$,
  remoteComputerNetworks$,
} from "../../signals/remote-control-setup.ts";

/** A selected computer network stays fixed throughout the connection form. */
export function ComputerNetworkSummary() {
  const { t } = useTranslation();
  const setup = useGet(remoteSetup$);
  const networks = useLoadable(remoteComputerNetworks$);
  const selected =
    networks.state === "hasData"
      ? networks.data.find((network) => {
          return network.id === setup?.networkId;
        })
      : undefined;
  if (networks.state === "hasError") {
    return <LoadErrorRow message={t("remoteControlSetup.failedLoad")} />;
  }
  if (networks.state === "loading") {
    return (
      <LoadingSkeleton label={t("remoteControlSetup.loading")} variant="text" />
    );
  }
  if (!selected) {
    return (
      <p role="alert" className="text-sm text-destructive">
        {t("remoteControlSetup.networkUnavailable")}
      </p>
    );
  }
  return (
    <p className="flex items-center gap-2 text-sm text-muted-foreground">
      <Network size={16} className="shrink-0" aria-hidden />
      <span>
        {t("remoteComputerSetup.usingNetwork", { name: selected.name })}
      </span>
    </p>
  );
}
