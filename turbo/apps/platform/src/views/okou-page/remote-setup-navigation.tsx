import { RemoteBackButton } from "./remote-form-footer.tsx";
import { Laptop } from "lucide-react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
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
const VNC_STEPS = ["profile", "connection", "login", "trust"] as const;

export function RemoteVncStepCounter() {
  const setup = useGet(remoteSetup$);
  if (setup?.protocol !== "vnc") {
    return null;
  }
  const current = VNC_STEPS.indexOf(setup.vncStep) + 1;
  return (
    <span
      aria-live="polite"
      className="shrink-0 text-sm leading-6 tabular-nums text-muted-foreground"
    >
      {current} / {VNC_STEPS.length}
    </span>
  );
}

export function RemoteVncStepProgress() {
  const setup = useGet(remoteSetup$);
  if (setup?.protocol !== "vnc") {
    return null;
  }
  const current = VNC_STEPS.indexOf(setup.vncStep) + 1;
  return (
    <div className="flex gap-2" aria-hidden="true">
      {VNC_STEPS.map((step, index) => {
        return (
          <div
            key={step}
            className={
              index + 1 <= current
                ? "h-1 flex-1 rounded-full bg-primary"
                : "h-1 flex-1 rounded-full bg-muted"
            }
          />
        );
      })}
    </div>
  );
}

export function RemoteSetupCaption({
  description,
}: {
  readonly description?: string | null;
}) {
  const id = useGet(selectedRemoteDeviceId$);
  return (
    <span className="flex items-center gap-2 text-left">
      {id ? <DeviceName id={id} fallback={description} /> : description}
    </span>
  );
}
export function RemoteSetupNavigation({
  saving = false,
}: {
  readonly saving?: boolean;
}) {
  const back = useSet(goBackRemoteSetup$);
  const setup = useGet(remoteSetup$);
  // Pending VNC saves lock the fields but allow reviewing earlier steps.
  const disabled =
    saving && (setup?.protocol !== "vnc" || setup.vncStep === "profile");
  return <RemoteBackButton onClick={back} disabled={disabled} />;
}
