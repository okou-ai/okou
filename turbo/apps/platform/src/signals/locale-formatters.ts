import { computed } from "ccstate";
import { locale$ } from "./locale.ts";
import { userPreferences$ } from "./okou-page/settings/user-preferences.ts";

// Constructing an Intl formatter is expensive; formatting with an existing one
// is cheap. Each export is a computed formatter that ccstate keeps until the
// app locale or display time zone changes. Consumers only use side-effect-free
// methods such as format, formatToParts, resolvedOptions, compare, and segment.

/** IANA zone of the browser environment. */
export const browserTimeZone$ = computed(() => {
  return new Intl.DateTimeFormat().resolvedOptions().timeZone;
});

/** The user's preferred zone, falling back to the browser zone. */
export const displayTimeZone$ = computed(async (get) => {
  const preferences = await get(userPreferences$);
  return preferences.timezone || get(browserTimeZone$);
});

function appDateTimeFormat(options: Intl.DateTimeFormatOptions) {
  return computed((get) => {
    return new Intl.DateTimeFormat(get(locale$), options);
  });
}

function utcDateTimeFormat(options: Intl.DateTimeFormatOptions) {
  return appDateTimeFormat({ ...options, timeZone: "UTC" });
}

/** Rendered in the user's display zone; resolves after user preferences. */
function displayDateTimeFormat(
  options: Intl.DateTimeFormatOptions,
  locale?: string,
) {
  return computed(async (get) => {
    const timeZone = await get(displayTimeZone$);
    return new Intl.DateTimeFormat(locale ?? get(locale$), {
      ...options,
      timeZone,
    });
  });
}

function appNumberFormat(options: Intl.NumberFormatOptions) {
  return computed((get) => {
    return new Intl.NumberFormat(get(locale$), options);
  });
}

// Dates in the browser environment zone.

export const monthDayTimeFormat$ = appDateTimeFormat({
  month: "short",
  day: "numeric",
  hour: "numeric",
  minute: "2-digit",
});

export const timeFormat$ = appDateTimeFormat({
  hour: "numeric",
  minute: "2-digit",
});

export const monthDayFormat$ = appDateTimeFormat({
  month: "short",
  day: "numeric",
});

export const monthDayYearFormat$ = appDateTimeFormat({
  month: "short",
  day: "numeric",
  year: "numeric",
});

export const mediumDateTimeFormat$ = appDateTimeFormat({
  dateStyle: "medium",
  timeStyle: "short",
});

export const fullDateFormat$ = appDateTimeFormat({ dateStyle: "full" });

export const monthYearFormat$ = appDateTimeFormat({
  month: "long",
  year: "numeric",
});

/** Default numeric date, matching `Date#toLocaleDateString(locale)`. */
export const numericDateFormat$ = appDateTimeFormat({});

/** Default numeric date and time, matching `Date#toLocaleString(locale)`. */
export const numericDateTimeFormat$ = appDateTimeFormat({
  year: "numeric",
  month: "numeric",
  day: "numeric",
  hour: "numeric",
  minute: "numeric",
  second: "numeric",
});

export const weekdayLongFormat$ = appDateTimeFormat({ weekday: "long" });

export const clockTimeMsFormat$ = appDateTimeFormat({
  fractionalSecondDigits: 3,
  hour: "2-digit",
  hourCycle: "h23",
  minute: "2-digit",
  second: "2-digit",
});

export const zonedDateTimeFormat$ = appDateTimeFormat({
  month: "short",
  day: "numeric",
  year: "numeric",
  hour: "numeric",
  minute: "2-digit",
  timeZoneName: "short",
});

/** Content that deliberately follows the browser languages, not the app. */
export const browserExactDateTimeFormat$ = computed(() => {
  return new Intl.DateTimeFormat(
    navigator.languages.length > 0
      ? [...navigator.languages]
      : [navigator.language],
    { dateStyle: "medium", timeStyle: "long" },
  );
});

// Dates in UTC.

export const utcTimeFormat$ = utcDateTimeFormat({
  hour: "numeric",
  minute: "2-digit",
});

export const utcWeekdayShortFormat$ = utcDateTimeFormat({ weekday: "short" });

export const utcWeekdayLongFormat$ = utcDateTimeFormat({ weekday: "long" });

export const utcNumericDateFormat$ = utcDateTimeFormat({});

// Dates in the user's display zone.

export const displayMediumDateFormat$ = displayDateTimeFormat({
  dateStyle: "medium",
});

export const displayLongDateFormat$ = displayDateTimeFormat({
  dateStyle: "long",
});

export const displayExactDateTimeFormat$ = displayDateTimeFormat({
  dateStyle: "medium",
  timeStyle: "long",
});

export const displayMediumDateTimeFormat$ = displayDateTimeFormat({
  dateStyle: "medium",
  timeStyle: "short",
});

export const displayZonedDateTimeFormat$ = displayDateTimeFormat({
  year: "numeric",
  month: "short",
  day: "numeric",
  hour: "numeric",
  minute: "2-digit",
  timeZoneName: "short",
});

/** Locale-independent calendar-day parts in the user's display zone. */
export const displayCalendarDayFormat$ = displayDateTimeFormat(
  {
    calendar: "gregory",
    numberingSystem: "latn",
    year: "numeric",
    month: "numeric",
    day: "numeric",
  },
  "en-US",
);

// Numbers.

export const numberFormat$ = appNumberFormat({});

export const usdFormat$ = appNumberFormat({
  style: "currency",
  currency: "USD",
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});

export const usdWholeFormat$ = appNumberFormat({
  style: "currency",
  currency: "USD",
  minimumFractionDigits: 0,
  maximumFractionDigits: 0,
});

export const durationUnitFormats$ = computed((get) => {
  const locale = get(locale$);
  const unit = (unit: "day" | "hour" | "minute") => {
    return new Intl.NumberFormat(locale, {
      style: "unit",
      unit,
      unitDisplay: "narrow",
    });
  };
  return { day: unit("day"), hour: unit("hour"), minute: unit("minute") };
});

export const unitListFormat$ = computed((get) => {
  return new Intl.ListFormat(get(locale$), { style: "narrow", type: "unit" });
});

export const byteFormats$ = computed((get) => {
  const locale = get(locale$);
  const unit = (
    unit: "byte" | "kilobyte" | "megabyte" | "gigabyte",
    maximumFractionDigits: 0 | 1,
  ) => {
    return new Intl.NumberFormat(locale, {
      style: "unit",
      unit,
      unitDisplay: "short",
      maximumFractionDigits,
    });
  };
  return {
    byte: { whole: unit("byte", 0), oneDecimal: unit("byte", 0) },
    kilobyte: { whole: unit("kilobyte", 0), oneDecimal: unit("kilobyte", 1) },
    megabyte: { whole: unit("megabyte", 0), oneDecimal: unit("megabyte", 1) },
    gigabyte: { whole: unit("gigabyte", 0), oneDecimal: unit("gigabyte", 1) },
  };
});

// Relative time and collation.

export const relativeTimeFormat$ = computed((get) => {
  return new Intl.RelativeTimeFormat(get(locale$), { numeric: "auto" });
});

export const nameCollator$ = computed((get) => {
  return new Intl.Collator(get(locale$), {
    numeric: true,
    sensitivity: "base",
  });
});
