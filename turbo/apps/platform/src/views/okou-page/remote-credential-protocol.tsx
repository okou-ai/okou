import { SegmentControl, SegmentControlItem } from "@okouai/ui";
import { useGet, useSet, useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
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
    <SegmentControl
      size="sm"
      className="justify-self-start"
      aria-label={t(($) => {
        return $.connectors.catalog.remoteControl.type;
      })}
      value={protocol}
      disabled={disabled}
      onValueChange={(value) => {
        if ((value === "ssh" || value === "vnc") && value !== protocol) {
          detach(
            open({ kind: "create-credential", protocol: value }, lifetime),
            Reason.DomCallback,
          );
        }
      }}
    >
      <SegmentControlItem value="ssh" disabled={!ssh}>
        {t(($) => {
          return $.ssh.label;
        })}
      </SegmentControlItem>
      <SegmentControlItem value="vnc" disabled={!vnc}>
        {t(($) => {
          return $.vnc.label;
        })}
      </SegmentControlItem>
    </SegmentControl>
  );
}
