import { useGet, useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { LoadErrorRow } from "@okouai/ui";
import {
  openRemoteConnectionEditor$,
  sshCloudflareConfigId,
  type RemoteConnectionEditor,
} from "../../signals/remote-resource-detail.ts";
import { RemoteEditButton } from "./remote-form-footer.tsx";
import { cloudflareAccessConfigs$ } from "../../signals/cloudflare-access.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function RemoteConnectionEditButton({
  resource,
}: {
  readonly resource: RemoteConnectionEditor;
}) {
  const { t } = useTranslation();
  const [opening, open] = useLoadableSet(openRemoteConnectionEditor$);
  const signal = useGet(pageSignal$);
  const configs = useLoadable(cloudflareAccessConfigs$);
  const disabled =
    resource.kind === "ssh" &&
    sshCloudflareConfigId(resource.connection) !== null &&
    (configs.state !== "hasData" || configs.data === null);
  return (
    <>
      {opening.state === "hasError" && (
        <LoadErrorRow
          className="order-first w-full"
          message={t(($) => {
            return resource.kind === "ssh"
              ? $.ssh.loadFailed
              : $.vnc.loadFailed;
          })}
        />
      )}
      <RemoteEditButton
        aria-label={t(($) => {
          return $.remoteControlSetup.editConnection;
        })}
        disabled={disabled}
        pending={opening.state === "loading"}
        onClick={() => {
          detach(open(resource, signal), Reason.DomCallback);
        }}
      />
    </>
  );
}
