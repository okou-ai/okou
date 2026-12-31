import { useGet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Button } from "@okouai/ui/components/ui/button";
import { settingsActionSignal$ } from "../../../../signals/okou-page/settings/settings-dialog.ts";
import { createWelcomeThread$ } from "../../../../signals/okou-page/settings/welcome-thread.ts";
import { detach, isAbortError, Reason } from "../../../../signals/utils.ts";
import { SettingsRow } from "./settings-list.tsx";

export function WelcomeThreadCard() {
  const { t } = useTranslation();
  const [result, create] = useLoadableSet(createWelcomeThread$);
  // Dismissal aborts this signal before the closing animation finishes.
  const actionSignal = useGet(settingsActionSignal$);
  const pending = result.state === "loading";
  const error = result.state === "hasError" ? result.error : undefined;

  return (
    <SettingsRow
      setting="welcome-thread"
      below
      title={t(($) => {
        return $.settings.preferences.debug.welcomeThread.title;
      })}
      description={t(($) => {
        return $.settings.preferences.debug.welcomeThread.description;
      })}
      status={
        error !== undefined &&
        !isAbortError(error) && (
          <p role="alert" className="text-[13px] text-destructive">
            {t(($) => {
              return $.settings.preferences.debug.welcomeThread.failed;
            })}
          </p>
        )
      }
    >
      <Button
        type="button"
        size="sm"
        variant="neutral"
        disabled={pending || !actionSignal}
        onClick={() => {
          if (actionSignal) {
            detach(create(actionSignal), Reason.DomCallback);
          }
        }}
      >
        {pending
          ? t(($) => {
              return $.settings.preferences.debug.welcomeThread.creating;
            })
          : t(($) => {
              return $.settings.preferences.debug.welcomeThread.create;
            })}
      </Button>
    </SettingsRow>
  );
}
