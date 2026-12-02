import { computed } from "ccstate";

import { locale$ } from "../locale.ts";
import { userPreferences$ } from "../okou-page/settings/user-preferences.ts";

export interface ArtifactDateFormatters {
  readonly date: Intl.DateTimeFormat;
  readonly exactDate: Intl.DateTimeFormat;
  readonly calendarDay: Intl.DateTimeFormat;
  readonly heading: Intl.DateTimeFormat;
}

function createArtifactDateFormatters(
  locale: string,
  timezone: string,
): ArtifactDateFormatters {
  return {
    date: new Intl.DateTimeFormat(locale, {
      timeZone: timezone,
      dateStyle: "medium",
    }),
    exactDate: new Intl.DateTimeFormat(locale, {
      timeZone: timezone,
      dateStyle: "medium",
      timeStyle: "long",
    }),
    calendarDay: new Intl.DateTimeFormat("en-US", {
      timeZone: timezone,
      calendar: "gregory",
      numberingSystem: "latn",
      year: "numeric",
      month: "numeric",
      day: "numeric",
    }),
    heading: new Intl.DateTimeFormat(locale, {
      timeZone: timezone,
      dateStyle: "long",
    }),
  };
}

// Reuse the current formatters across all rows and paging updates. Browser
// defaults keep metadata requests from blocking cards while preferences load.
export const defaultArtifactDateFormatters$ = computed((get) => {
  return createArtifactDateFormatters(
    get(locale$),
    new Intl.DateTimeFormat().resolvedOptions().timeZone,
  );
});

export const artifactDateFormatters$ = computed(async (get) => {
  const locale = get(locale$);
  const preferences = await get(userPreferences$);
  return createArtifactDateFormatters(locale, preferences.timezone);
});
