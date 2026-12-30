import type { SendMode } from "@okouai/api-contracts/contracts/user-preferences";
import { ToggleButton } from "@okouai/ui";
import { useGet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Keyboard } from "lucide-react";
import { useTranslation } from "react-i18next";

import { updateSendMode$ } from "../../../../signals/okou-page/settings/send-mode-preference.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { sendMode$ } from "../../../../signals/send-mode.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { PreferenceCardRow } from "./preference-card-row.tsx";

const SEND_OPTIONS: readonly SendMode[] = ["enter", "cmd-enter"];

export function useSendModePreference() {
  const prefsLoadable = useLastLoadable(sendMode$);
  const current: SendMode =
    prefsLoadable.state === "hasData" ? prefsLoadable.data : "enter";
  const [saveLoadable, saveSendMode] = useLoadableSet(updateSendMode$);
  const saving = saveLoadable.state === "loading";
  const pageSignal = useGet(pageSignal$);

  const onChange = (value: SendMode) => {
    detach(saveSendMode(value, pageSignal), Reason.DomCallback);
  };

  return {
    current,
    disabled: saving || prefsLoadable.state !== "hasData",
    onChange,
  };
}

export function SendModePreference() {
  const { t } = useTranslation();
  const { current, disabled, onChange } = useSendModePreference();

  return (
    <PreferenceCardRow
      icon={Keyboard}
      title={t(($) => {
        return $.settings.preferences.send.title;
      })}
      description={
        current === "enter"
          ? t(($) => {
              return $.settings.preferences.send.enterDescription;
            })
          : t(($) => {
              return $.settings.preferences.send.cmdEnterDescription;
            })
      }
    >
      <div className="flex flex-wrap gap-2 shrink-0">
        {SEND_OPTIONS.map((value) => {
          const isActive = current === value;
          const label =
            value === "enter"
              ? t(($) => {
                  return $.settings.preferences.send.enter;
                })
              : t(($) => {
                  return $.settings.preferences.send.cmdEnter;
                });
          return (
            <ToggleButton
              key={value}
              type="button"
              selected={isActive}
              disabled={disabled}
              onClick={() => {
                onChange(value);
              }}
            >
              {label}
            </ToggleButton>
          );
        })}
      </div>
    </PreferenceCardRow>
  );
}
