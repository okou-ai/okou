import { Skeleton } from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  mountRemoteDeviceDirectory$,
  remoteDevicesEnabled$,
} from "../../signals/remote-devices.ts";
import { RemoteDeviceDirectory } from "./remote-device-directory.tsx";
import {
  GuidedRemoteControlPanel,
  GuidedPrivateNetworkPanel,
} from "./remote-guided-directory.tsx";

export function RemoteControlPanel({ covered }: { readonly covered: boolean }) {
  const enabled = useLastLoadable(remoteDevicesEnabled$);
  const session = useGet(authenticatedSessionKey$);
  const mount = useSet(mountRemoteDeviceDirectory$);
  if (enabled.state === "loading") {
    return <Skeleton className="h-28 w-full" />;
  }
  if (enabled.state === "hasData" && enabled.data) {
    return (
      <div key={session} ref={mount}>
        <RemoteDeviceDirectory covered={covered} />
      </div>
    );
  }
  return <GuidedRemoteControlPanel covered={covered} />;
}

export function PrivateNetworkPanel({
  covered,
}: {
  readonly covered: boolean;
}) {
  return <GuidedPrivateNetworkPanel covered={covered} />;
}
