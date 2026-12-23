import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { Button } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { paidToolDisabledMessage } from "../../signals/okou-page/paid-tools.ts";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { ComposerNoticeTray } from "./composer-notice-tray.tsx";

/** Only a settled warning takes priority over the temporary model. */
export function useComposerPaidToolNotice(signals: ComposerSignals) {
  const { t } = useTranslation();
  const blocked = useLoadable(signals.blockedPaidTools$);
  const openSettings = useSet(openSettingsDialogAt$);
  const signal = useViewSignal();
  const imageMode = useGet(signals.create.mode$) === "image";
  if (
    blocked.state === "loading" ||
    (blocked.state === "hasData" && (imageMode || blocked.data.length === 0))
  ) {
    return null;
  }
  if (blocked.state === "hasError") {
    return (
      <ComposerNoticeTray role="status">
        <span className="min-w-0 max-w-full text-muted-foreground">
          {t(($) => {
            return $.settings.paidTools.loadError;
          })}
        </span>
      </ComposerNoticeTray>
    );
  }
  return (
    <ComposerNoticeTray role="status">
      <span className="min-w-0 max-w-full text-muted-foreground">
        {blocked.data.map(paidToolDisabledMessage).join(" ")}
      </span>
      <div className="ml-auto flex shrink-0 items-center">
        <Button
          type="button"
          variant="ghost"
          size="xs"
          className="text-xs font-medium text-foreground"
          onClick={() => {
            detach(openSettings("tools", signal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.settings.paidTools.openSettings;
          })}
        </Button>
      </div>
    </ComposerNoticeTray>
  );
}
