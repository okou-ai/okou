import { useGet, useSet } from "ccstate-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { mountRemoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { RemoteDeviceDirectory } from "./remote-device-directory.tsx";

export function RemoteControlPanel() {
  const session = useGet(authenticatedSessionKey$);
  const mount = useSet(mountRemoteDeviceDirectory$);
  return (
    <div key={session} ref={mount}>
      <RemoteDeviceDirectory />
    </div>
  );
}
