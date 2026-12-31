import { SourceChoices } from "../../../for-you-sources.tsx";
import { useTranslation } from "react-i18next";
import { MorningBriefSettings } from "../morning-brief-settings.tsx";
import { ProactiveSuggestionsSettings } from "../proactive-settings.tsx";
import { SettingsGroup } from "../settings-list.tsx";

export function ProactiveSection() {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.settings.dialog.sections.proactiveLearning.title;
  });

  return (
    <SettingsGroup
      label={title}
      footer={t(($) => {
        return $.myOkou.proactiveSettings.sourcesHint;
      })}
    >
      <MorningBriefSettings />
      <ProactiveSuggestionsSettings />
      <SourceChoices />
    </SettingsGroup>
  );
}
