import { useGet } from "ccstate-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { DeviceChatDialog } from "./device-chat.tsx";
import { RemoteDeviceDirectory } from "./remote-device-directory.tsx";

export function RemoteControlPanel() {
  const session = useGet(authenticatedSessionKey$);
  return (
    <div key={session}>
      <RemoteDeviceDirectory />
      <DeviceChatDialog />
    </div>
  );
}
