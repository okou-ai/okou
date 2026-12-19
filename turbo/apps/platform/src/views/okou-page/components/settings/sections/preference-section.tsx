import { useGet, useLastResolved, useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Sun, Moon, Monitor, Palette } from "lucide-react";
import { surfaceVariants, ToggleButton } from "@okouai/ui";

import {
  updateThemePreference$,
  themePreference$,
  type ThemePreference,
} from "../../../../../signals/theme.ts";
import { accountSettingsDialogEnabled$ } from "../../../../../signals/clerk-account-settings.ts";
import { pageSignal$ } from "../../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { TimezoneSettings } from "../timezone-settings.tsx";
import { EmailSubscriptionSettings } from "../email-subscription-settings.tsx";
import { SettingsSectionHeading } from "../settings-section-heading.tsx";
import { AccountSection } from "./account-section.tsx";
import { LanguageSettings } from "../language-settings.tsx";
import { ColorThemeSettings } from "../color-theme-settings.tsx";
import { PreferenceCardRow } from "../preference-card-row.tsx";

const THEME_OPTIONS: readonly {
  value: ThemePreference;
  icon: typeof Sun;
}[] = [
  { value: "light", icon: Sun },
  { value: "dark", icon: Moon },
  { value: "system", icon: Monitor },
];

function AppearanceBlock() {
  const { t } = useTranslation();
  const prefLoadable = useLoadable(themePreference$);
  const current =
    prefLoadable.state === "hasData" ? prefLoadable.data : "system";
  const [updateLoadable, updateTheme] = useLoadableSet(updateThemePreference$);
  const pageSignal = useGet(pageSignal$);
  const saving = updateLoadable.state === "loading";

  const handleChange = (value: ThemePreference) => {
    detach(updateTheme(value, pageSignal), Reason.DomCallback);
  };

  return (
    <div className="flex flex-col gap-3">
      <PreferenceCardRow
        icon={Palette}
        title={t(($) => {
          return $.settings.preferences.appearance.theme.title;
        })}
        description={t(($) => {
          return $.settings.preferences.appearance.theme.description;
        })}
      >
        <div className="flex flex-wrap gap-2 shrink-0">
          {THEME_OPTIONS.map(({ value, icon: Icon }) => {
            const isActive = current === value;
            const label =
              value === "light"
                ? t(($) => {
                    return $.settings.preferences.appearance.theme.light;
                  })
                : value === "dark"
                  ? t(($) => {
                      return $.settings.preferences.appearance.theme.dark;
                    })
                  : t(($) => {
                      return $.settings.preferences.appearance.theme.system;
                    });
            return (
              <ToggleButton
                key={value}
                type="button"
                selected={isActive}
                disabled={saving}
                onClick={() => {
                  handleChange(value);
                }}
              >
                <Icon size={15} />
                {label}
              </ToggleButton>
            );
          })}
        </div>
      </PreferenceCardRow>
    </div>
  );
}

export function PreferenceSection() {
  const accountSettingsEnabled = useLastResolved(accountSettingsDialogEnabled$);
  const { t } = useTranslation();

  return (
    <div className="flex flex-col gap-8">
      {accountSettingsEnabled === false && (
        <section className="flex flex-col gap-3">
          <SettingsSectionHeading
            title={t(($) => {
              return $.settings.accountMenu.accountSettings;
            })}
          />
          <AccountSection />
        </section>
      )}

      <section
        className="flex flex-col gap-3"
        aria-labelledby="email-subscriptions-heading"
      >
        <div id="email-subscriptions-heading">
          <SettingsSectionHeading
            title={t(($) => {
              return $.settings.preferences.emailSubscription.sectionTitle;
            })}
          />
        </div>
        <div
          className={surfaceVariants({
            className: "overflow-hidden",
          })}
        >
          <EmailSubscriptionSettings />
        </div>
      </section>

      <section className="flex flex-col gap-3">
        <SettingsSectionHeading
          title={t(($) => {
            return $.settings.preferences.appearance.sectionTitle;
          })}
          description={t(($) => {
            return $.settings.preferences.appearance.description;
          })}
        />
        <AppearanceBlock />
        <ColorThemeSettings />
        <LanguageSettings />
      </section>

      <section className="flex flex-col gap-3">
        <SettingsSectionHeading
          title={t(($) => {
            return $.settings.preferences.timezone.sectionTitle;
          })}
          description={t(($) => {
            return $.settings.preferences.timezone.description;
          })}
        />
        <TimezoneSettings />
      </section>
    </div>
  );
}
