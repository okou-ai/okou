import { Skeleton } from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  mountRemoteDeviceDirectory$,
  remoteDevicesEnabled$,
} from "../../signals/remote-devices.ts";
import { RemoteDeviceDirectory } from "./remote-device-directory.tsx";

export function RemoteControlPanel() {
  const enabled = useLastLoadable(remoteDevicesEnabled$);
  const session = useGet(authenticatedSessionKey$);
  const mount = useSet(mountRemoteDeviceDirectory$);
  if (enabled.state === "loading") {
    return <Skeleton className="h-28 w-full" />;
  }
  if (enabled.state === "hasData" && enabled.data) {
    return (
      <div key={session} ref={mount}>
        <RemoteDeviceDirectory />
      </div>
    );
  }
  return null;
}
