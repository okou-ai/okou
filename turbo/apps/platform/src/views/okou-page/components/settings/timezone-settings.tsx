import { listRowDividerClassName } from "@okouai/ui";
import type { Select as SelectPrimitive } from "@base-ui/react/select";
import { useGet, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Field } from "@base-ui/react/field";
import { browserTimeZone$ } from "../../../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui/components/ui/select";
import { Skeleton } from "@okouai/ui/components/ui/skeleton";
import { Loader2 } from "lucide-react";
import {
  userPreferences$,
  updateUserPreference$,
} from "../../../../signals/okou-page/settings/user-preferences.ts";
import {
  COMMON_TIMEZONES,
  getTimezoneLabel,
} from "../../../../signals/okou-page/cron.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { SettingsRow } from "./settings-list.tsx";

function useTimezoneNames(): Readonly<Record<string, string>> {
  const { t } = useTranslation();
  return {
    "Etc/UTC": t(($) => {
      return $.settings.preferences.timezone.zones.utc;
    }),
    "America/New_York": t(($) => {
      return $.settings.preferences.timezone.zones.eastern;
    }),
    "America/Chicago": t(($) => {
      return $.settings.preferences.timezone.zones.central;
    }),
    "America/Denver": t(($) => {
      return $.settings.preferences.timezone.zones.mountain;
    }),
    "America/Los_Angeles": t(($) => {
      return $.settings.preferences.timezone.zones.losAngeles;
    }),
    "America/Anchorage": t(($) => {
      return $.settings.preferences.timezone.zones.alaska;
    }),
    "Pacific/Honolulu": t(($) => {
      return $.settings.preferences.timezone.zones.hawaii;
    }),
    "America/Toronto": t(($) => {
      return $.settings.preferences.timezone.zones.toronto;
    }),
    "America/Vancouver": t(($) => {
      return $.settings.preferences.timezone.zones.vancouver;
    }),
    "America/Sao_Paulo": t(($) => {
      return $.settings.preferences.timezone.zones.brasilia;
    }),
    "Europe/London": t(($) => {
      return $.settings.preferences.timezone.zones.london;
    }),
    "Europe/Berlin": t(($) => {
      return $.settings.preferences.timezone.zones.berlin;
    }),
    "Europe/Paris": t(($) => {
      return $.settings.preferences.timezone.zones.paris;
    }),
    "Europe/Moscow": t(($) => {
      return $.settings.preferences.timezone.zones.moscow;
    }),
    "Asia/Dubai": t(($) => {
      return $.settings.preferences.timezone.zones.dubai;
    }),
    "Asia/Kolkata": t(($) => {
      return $.settings.preferences.timezone.zones.india;
    }),
    "Asia/Shanghai": t(($) => {
      return $.settings.preferences.timezone.zones.shanghai;
    }),
    "Asia/Tokyo": t(($) => {
      return $.settings.preferences.timezone.zones.tokyo;
    }),
    "Asia/Seoul": t(($) => {
      return $.settings.preferences.timezone.zones.seoul;
    }),
    "Asia/Singapore": t(($) => {
      return $.settings.preferences.timezone.zones.singapore;
    }),
    "Australia/Sydney": t(($) => {
      return $.settings.preferences.timezone.zones.sydney;
    }),
    "Pacific/Auckland": t(($) => {
      return $.settings.preferences.timezone.zones.auckland;
    }),
  };
}

export function TimezoneSettings() {
  const { t } = useTranslation();
  const timezoneNames = useTimezoneNames();
  const preferences = useLastResolved(userPreferences$);
  const [tzLoadable, updatePreference] = useLoadableSet(updateUserPreference$);
  const pageSignal = useGet(pageSignal$);
  const browserTimeZone = useGet(browserTimeZone$);

  const loading = tzLoadable.state === "loading";
  const currentTimezone = preferences?.timezone ?? browserTimeZone;

  const handleChange = (
    value: string | null,
    details: SelectPrimitive.Root.ChangeEventDetails,
  ) => {
    if (value === null || loading) {
      details.cancel();
      return;
    }
    // Displaying the browser timezone does not make it a saved preference.
    // An explicit selection can persist it; replaying the display cannot.
    if (
      preferences?.timezone === null &&
      value === currentTimezone &&
      details.reason === "none"
    ) {
      return;
    }
    if (value !== preferences?.timezone) {
      detach(
        updatePreference({ timezone: value }, pageSignal),
        Reason.DomCallback,
      );
    }
  };

  if (!preferences) {
    return (
      <SettingsRow
        title={<Skeleton className="h-4 w-28" />}
        description={<Skeleton className="h-3 w-48" />}
      >
        <Skeleton className="h-8 w-40 rounded-lg" />
      </SettingsRow>
    );
  }

  const timezoneOptions = (COMMON_TIMEZONES as readonly string[]).includes(
    currentTimezone,
  )
    ? COMMON_TIMEZONES
    : [currentTimezone, ...COMMON_TIMEZONES];

  const timezoneItems = timezoneOptions.map((value) => {
    return { value, label: getTimezoneLabel(value, timezoneNames[value]) };
  });

  return (
    <Field.Root
      data-slot="timezone-setting"
      className={listRowDividerClassName}
    >
      <SettingsRow
        setting="timezone"
        below
        title={
          <Field.Label render={<span />} nativeLabel={false}>
            {t(($) => {
              return $.settings.preferences.timezone.rowTitle;
            })}
          </Field.Label>
        }
        description={t(($) => {
          return $.settings.preferences.timezone.rowDescription;
        })}
      >
        <div className="relative min-w-0">
          <Select
            items={timezoneItems}
            value={currentTimezone}
            onValueChange={handleChange}
            disabled={loading}
          >
            <SelectTrigger variant="neutral" size="sm">
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              {timezoneItems.map((item) => {
                return (
                  <SelectItem key={item.value} value={item.value}>
                    {item.label}
                  </SelectItem>
                );
              })}
            </SelectContent>
          </Select>
          {loading && (
            <div className="absolute inset-0 flex items-center justify-end pr-8">
              <Loader2
                size={16}
                className="animate-spin text-muted-foreground"
              />
            </div>
          )}
        </div>
      </SettingsRow>
    </Field.Root>
  );
}
