import { Button } from "@okouai/ui";
import { ArrowLeft, Laptop } from "lucide-react";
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

function DeviceName({
  id,
  fallback,
}: {
  readonly id: string;
  readonly fallback?: string | null;
}) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find((item) => {
    return item.id === id;
  });
  return device ? (
    <span className="inline-flex min-w-0 items-center gap-1.5">
      <Laptop size={15} className="shrink-0" aria-hidden />
      <span className="truncate">{device.displayName}</span>
    </span>
  ) : (
    fallback
  );
}
export function RemoteSetupCaption({
  description,
}: {
  readonly description?: string | null;
}) {
  const id = useGet(selectedRemoteDeviceId$);
  const setup = useGet(remoteSetup$);
  return (
    <span className="flex items-center justify-between gap-2 text-left">
      {id ? <DeviceName id={id} fallback={description} /> : description}
      {setup?.protocol === "vnc" && (
        <span className="ml-auto shrink-0 tabular-nums">
          {["profile", "connection", "login", "trust"].indexOf(setup.vncStep) +
            1}{" "}
          / 4
        </span>
      )}
    </span>
  );
}
export function RemoteSetupNavigation({
  saving = false,
}: {
  readonly saving?: boolean;
}) {
  const { t } = useTranslation();
  const back = useSet(goBackRemoteSetup$);
  const setup = useGet(remoteSetup$);
  // Pending VNC saves lock the fields but allow reviewing earlier steps.
  const disabled =
    saving && (setup?.protocol !== "vnc" || setup.vncStep === "profile");
  return (
    <Button
      type="button"
      variant="quiet"
      className="mr-auto"
      onClick={back}
      disabled={disabled}
    >
      <ArrowLeft size={16} aria-hidden />
      {t(($) => {
        return $.remoteControlSetup.back;
      })}
    </Button>
  );
}
