import { nowDate } from "./time.ts";

export interface ChatDateDivider {
  readonly createdAt: string;
  readonly label: string | null;
}

export interface ChatDateDividerFormats {
  readonly relative: Intl.RelativeTimeFormat;
  readonly monthDay: Intl.DateTimeFormat;
  readonly monthDayYear: Intl.DateTimeFormat;
}

/** Day boundaries for visible messages, using the viewer's local calendar. */
export function chatThreadDateDividers(
  events: readonly {
    readonly id: string;
    readonly createdAt: string;
    readonly inputCreatedAt?: string;
  }[],
  formats: ChatDateDividerFormats,
): ReadonlyMap<string, ChatDateDivider> {
  const today = nowDate();
  const yesterday = new Date(today);
  yesterday.setDate(yesterday.getDate() - 1);
  const todayKey = today.toDateString();
  const yesterdayKey = yesterday.toDateString();
  const datedEvents = events.map((event) => {
    // A prompt belongs to the day it was sent, even if delivery was confirmed later.
    const createdAt = event.inputCreatedAt ?? event.createdAt;
    return { id: event.id, createdAt, date: new Date(createdAt) };
  });
  const hasYesterday = datedEvents.some(({ date }) => {
    return date.toDateString() === yesterdayKey;
  });
  const locale = formats.relative.resolvedOptions().locale;
  const dividers = new Map<string, ChatDateDivider>();
  let previousDay: string | undefined;

  for (const { id, createdAt, date } of datedEvents) {
    const day = date.toDateString();
    if (day === previousDay) {
      continue;
    }
    previousDay = day;
    let label: string | null;
    if (day === todayKey && !hasYesterday) {
      label = null;
    } else if (day === todayKey || day === yesterdayKey) {
      const relative = formats.relative.format(
        day === todayKey ? 0 : -1,
        "day",
      );
      label = relative.charAt(0).toLocaleUpperCase(locale) + relative.slice(1);
    } else {
      label = (
        date.getFullYear() !== today.getFullYear()
          ? formats.monthDayYear
          : formats.monthDay
      ).format(date);
    }
    dividers.set(id, { createdAt, label });
  }

  return dividers;
}
