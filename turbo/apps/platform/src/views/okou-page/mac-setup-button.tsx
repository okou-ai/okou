import { Button } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { thisMac$ } from "../../signals/desktop-computer.ts";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function MacSetupButton({
  className,
  onOpen,
}: {
  readonly className?: string;
  readonly onOpen?: () => void;
}) {
  const { t } = useTranslation();
  const mac = useGet(thisMac$);
  const open = useSet(openSettingsDialogAt$);
  const signal = useGet(pageSignal$);
  if (!mac) {
    return null;
  }
  return (
    <Button
      size="sm"
      variant="neutral"
      className={className}
      aria-haspopup="dialog"
      onClick={() => {
        onOpen?.();
        detach(
          open(mac.settings ? "computer-use" : "this-mac", signal),
          Reason.DomCallback,
        );
      }}
    >
      {t(($) => {
        return mac.permissionsReady
          ? $.remoteControlSetup.computerUse
          : $.thisMac.setupComputer;
      })}
    </Button>
  );
}
