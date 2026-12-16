import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { Button } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { paidToolDisabledMessage } from "../../signals/okou-page/paid-tools.ts";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ComposerNoticeTray } from "./composer-notice-tray.tsx";

/** Only a settled warning takes priority over the temporary model. */
export function useComposerPaidToolNotice(signals: ComposerSignals) {
  const { t } = useTranslation();
  const blocked = useLoadable(signals.blockedPaidTools$);
  const openSettings = useSet(openSettingsDialogAt$);
  const signal = useGet(pageSignal$);
  const imageMode = useGet(signals.create.mode$) === "image";
  const picker = useLoadable(signals.imageModelPicker.visible$);
  const clearTask = useSet(signals.taskChips.selectTask$);
  if (
    blocked.state === "loading" ||
    (imageMode &&
      blocked.state === "hasData" &&
      (picker.state === "loading" ||
        (picker.state === "hasData" && picker.data))) ||
    (blocked.state === "hasData" && blocked.data.length === 0)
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
        {imageMode && blocked.data.includes("image-generation") && (
          <Button
            type="button"
            variant="secondary"
            size="xs"
            className="bg-transparent text-xs font-normal text-gray-700 hover:bg-state-hover active:bg-state-pressed"
            onClick={() => {
              clearTask(null);
            }}
          >
            {t(($) => {
              return $.settings.shared.discard;
            })}
          </Button>
        )}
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
