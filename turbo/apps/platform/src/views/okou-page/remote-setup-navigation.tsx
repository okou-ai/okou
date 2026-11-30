import { Button } from "@okouai/ui";
import { ArrowLeft } from "lucide-react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  goBackRemoteSetup$,
  remoteSetup$,
} from "../../signals/remote-control-setup.ts";
import {
  remoteDeviceDirectory$,
  selectedRemoteDeviceId$,
} from "../../signals/remote-devices.ts";

export function RemoteSetupNavigation({
  disabled,
}: {
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const setup = useGet(remoteSetup$);
  const goBack = useSet(goBackRemoteSetup$);
  const id = useGet(selectedRemoteDeviceId$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find((item) => {
    return item.id === id;
  });
  return (
    <div className="flex items-center gap-2 text-xs text-muted-foreground">
      <Button variant="quiet" size="sm" onClick={goBack} disabled={disabled}>
        <ArrowLeft size={14} aria-hidden />
        {t(($) => {
          return $.remoteControlSetup.back;
        })}
      </Button>
      {setup?.step === "login" && device && (
        <span className="truncate">{device.displayName}</span>
      )}
      {setup?.protocol === "vnc" && setup.step === "login" && (
        <span className="ml-auto">
          {["profile", "connection", "login", "trust"].indexOf(setup.vncStep) +
            1}{" "}
          / 4
        </span>
      )}
    </div>
  );
}
