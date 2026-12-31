import { useTranslation } from "react-i18next";

import {
  ColorThemeSettings,
  TerminalThemeSettings,
} from "../color-theme-settings.tsx";
import { EmailSubscriptionSettings } from "../email-subscription-settings.tsx";
import { LanguageSettings } from "../language-settings.tsx";
import { SettingsGroup } from "../settings-list.tsx";
import { ThemeModeSettings } from "../theme-mode-settings.tsx";
import { TimezoneSettings } from "../timezone-settings.tsx";

export function PreferenceSection() {
  const { t } = useTranslation();

  return (
    <div className="flex flex-col gap-8">
      <SettingsGroup
        title={t(($) => {
          return $.settings.preferences.appearance.sectionTitle;
        })}
      >
        <ThemeModeSettings />
        <ColorThemeSettings />
        <TerminalThemeSettings />
      </SettingsGroup>

      <SettingsGroup
        title={t(($) => {
          return $.settings.preferences.regionTitle;
        })}
      >
        <LanguageSettings />
        <TimezoneSettings />
      </SettingsGroup>

      <SettingsGroup
        title={t(($) => {
          return $.settings.preferences.emailSubscription.sectionTitle;
        })}
      >
        <EmailSubscriptionSettings />
      </SettingsGroup>
    </div>
  );
}
