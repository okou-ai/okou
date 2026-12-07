import { useGet, useSet, useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { openDirectoryCredential$ } from "../../signals/okou-page/settings/remote-control-directory.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { sshCredentials$ } from "../../signals/ssh.ts";
import { vncCredentials$ } from "../../signals/vnc.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { RemoteRadioOptions } from "./remote-radio-options.tsx";

export function RemoteCredentialProtocol({
  protocol,
  disabled,
}: {
  readonly protocol: "ssh" | "vnc";
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const open = useSet(openDirectoryCredential$);
  const lifetime = useGet(pageSignal$);
  const ssh = useLastResolved(sshCredentials$);
  const vnc = useLastResolved(vncCredentials$);
  return (
    <RemoteRadioOptions
      ariaLabel={t(($) => {
        return $.connectors.catalog.remoteControl.type;
      })}
      value={protocol}
      disabled={disabled}
      onValueChange={(value) => {
        if (value !== protocol) {
          detach(
            open({ kind: "create-credential", protocol: value }, lifetime),
            Reason.DomCallback,
          );
        }
      }}
      options={[
        {
          value: "ssh",
          label: t(($) => {
            return $.ssh.label;
          }),
          disabled: !ssh,
        },
        {
          value: "vnc",
          label: t(($) => {
            return $.vnc.label;
          }),
          disabled: !vnc,
        },
      ]}
    />
  );
}
