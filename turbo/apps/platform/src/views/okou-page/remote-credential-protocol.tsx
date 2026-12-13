import { useGet, useSet, useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Radio, RadioGroup } from "@okouai/ui";
import { openDirectoryCredential$ } from "../../signals/okou-page/settings/remote-control-directory.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { sshCredentials$ } from "../../signals/ssh.ts";
import { vncCredentials$ } from "../../signals/vnc.ts";
import { detach, Reason } from "../../signals/utils.ts";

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
    <div className="grid gap-2">
      <span
        id="remote-credential-protocol-label"
        className="text-sm font-medium text-foreground"
      >
        {t(($) => {
          return $.connectors.catalog.remoteControl.type;
        })}
      </span>
      <RadioGroup
        aria-labelledby="remote-credential-protocol-label"
        value={protocol}
        disabled={disabled}
        className="grid gap-3 sm:grid-cols-2"
        onValueChange={(value) => {
          if ((value === "ssh" || value === "vnc") && value !== protocol) {
            detach(
              open({ kind: "create-credential", protocol: value }, lifetime),
              Reason.DomCallback,
            );
          }
        }}
      >
        {(["ssh", "vnc"] as const).map((value) => {
          const optionDisabled = value === "ssh" ? !ssh : !vnc;
          return (
            <label
              key={value}
              className="flex cursor-default items-center gap-3 rounded-lg border border-control-border p-3 hover:bg-gray-50 has-data-checked:border-primary has-data-checked:bg-gray-50 has-data-disabled:opacity-50"
            >
              <Radio
                value={value}
                disabled={optionDisabled}
                className="border-control-border"
              />
              <span className="text-sm font-medium">
                {t(($) => {
                  return value === "ssh" ? $.ssh.label : $.vnc.label;
                })}
              </span>
            </label>
          );
        })}
      </RadioGroup>
    </div>
  );
}
