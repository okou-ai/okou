import { useLastResolved } from "ccstate-react";
import { Cpu } from "lucide-react";
import { useTranslation } from "react-i18next";

import { userModels$ } from "../../../../../signals/external/user-models.ts";
import { resolveModelFirstStoredUserSelection } from "../../../../../signals/okou-page/model-default-selection.ts";
import { updateDefaultModelPreference$ } from "../../../../../signals/okou-page/settings/default-model-preference.ts";
import {
  ModelProviderPicker,
  useExplicitModelSelectionChange,
} from "../../model-provider-picker.tsx";
import { PreferenceCardRow } from "../preference-card-row.tsx";
import { SendModePreference } from "../send-mode-preference.tsx";

function DefaultModelPreference() {
  const { t } = useTranslation();
  const models = useLastResolved(userModels$);
  const { select: handleChange, selecting: mutating } =
    useExplicitModelSelectionChange({
      setModelSelection$: updateDefaultModelPreference$,
    });
  const current = resolveModelFirstStoredUserSelection(models);

  return (
    <PreferenceCardRow
      icon={Cpu}
      title={t(($) => {
        return $.settings.preferences.chat.defaultModel.title;
      })}
      description={t(($) => {
        return $.settings.preferences.chat.defaultModel.description;
      })}
    >
      <ModelProviderPicker
        value={current}
        onChange={handleChange}
        triggerClassName="h-9 w-full sm:w-[260px]"
        disabled={models === undefined || mutating}
      />
    </PreferenceCardRow>
  );
}

export function ChatSection() {
  return (
    <section className="flex flex-col gap-3">
      <DefaultModelPreference />
      <SendModePreference />
    </section>
  );
}
