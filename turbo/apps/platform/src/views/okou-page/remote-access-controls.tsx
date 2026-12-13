import { useGet, useLastResolved, useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";

import type { RemoteAccessProtocol } from "@okouai/api-contracts/contracts/chat-remote-access";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  remoteHostDefaults$,
  setRemoteHostDefault$,
} from "../../signals/remote-access.ts";
import { onDomEventFn } from "../../signals/utils.ts";
import { LoadingSwitch } from "../components/loading-switch.tsx";
import { cn } from "@okouai/ui/lib/utils";
import { sshIdentity$ } from "../../signals/ssh.ts";
import { remoteDevicesEnabled$ } from "../../signals/remote-devices.ts";

interface RemoteHostDefaultToggleProps {
  protocol: RemoteAccessProtocol;
  connectionId: string;
  inline?: boolean;
}

export function RemoteHostDefaultToggle(props: RemoteHostDefaultToggleProps) {
  const deviceMode = useLastResolved(remoteDevicesEnabled$);
  const identity = useLoadable(sshIdentity$);
  if (deviceMode || identity.state !== "hasData" || !identity.data) {
    return null;
  }
  return (
    <OwnerRemoteHostDefaultToggle
      key={`${identity.data}:${props.protocol}:${props.connectionId}`}
      {...props}
    />
  );
}

function OwnerRemoteHostDefaultToggle({
  protocol,
  connectionId,
  inline = false,
}: RemoteHostDefaultToggleProps) {
  const { t } = useTranslation();
  const defaults = useLoadable(remoteHostDefaults$);
  const previousDefaults = useLastResolved(remoteHostDefaults$);
  const [saving, update] = useLoadableSet(setRemoteHostDefault$);
  const signal = useGet(pageSignal$);
  const host = (
    defaults.state === "hasData" ? defaults.data : previousDefaults
  )?.[protocol].find((item) => {
    return item.connectionId === connectionId;
  });
  return (
    <div
      className={cn(
        "flex items-center justify-between gap-3",
        !inline && "border-t pt-3",
      )}
    >
      <span className="text-sm text-foreground">
        {t("chat.remoteAccess.defaultEnabled")}
      </span>
      {defaults.state === "hasError" ? (
        <div className="flex items-center gap-2">
          <span role="alert" className="text-xs text-destructive">
            {t("chat.remoteAccess.loadFailed")}
          </span>
        </div>
      ) : (
        <LoadingSwitch
          checked={host?.defaultEnabled ?? false}
          disabled={!host}
          loading={
            saving.state === "loading" ||
            (!host && defaults.state === "loading")
          }
          ariaLabel={t("chat.remoteAccess.defaultEnabled")}
          onCheckedChange={onDomEventFn(async (checked) => {
            await update(protocol, connectionId, checked, signal);
          })}
        />
      )}
    </div>
  );
}
