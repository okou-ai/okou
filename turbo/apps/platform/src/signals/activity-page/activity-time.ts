function pad(value: number, length: number): string {
  return String(value).padStart(length, "0");
}

function parseTimestamp(value: string | null | undefined): Date | null {
  if (typeof value !== "string") {
    return null;
  }

  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? null : date;
}

/**
 * Format an activity timestamp without the calendar date, using
 * `clockTimeMsFormat$`.
 */
export function formatActivityClockTime(
  timestamp: string,
  clockTimeFormat: Intl.DateTimeFormat,
): string {
  const date = parseTimestamp(timestamp);
  if (!date) {
    return timestamp.trim().length > 0 ? timestamp : "—";
  }

  return clockTimeFormat.format(date);
}

/** Number formatters for {@link formatActivityDurationMs}. */
export interface ActivityDurationFormats {
  /** `integerFormat$`. */
  readonly integer: Intl.NumberFormat;
  /** `oneDecimalFormat$`. */
  readonly oneDecimal: Intl.NumberFormat;
}

function formatSignedElapsedTime(
  deltaMs: number,
  clockSecondsFormat: Intl.NumberFormat,
): string {
  const sign = deltaMs < 0 ? "-" : "+";
  const absoluteMs = Math.abs(Math.round(deltaMs));
  const hours = Math.floor(absoluteMs / 3_600_000);
  const minutes = Math.floor(absoluteMs / 60_000) % 60;
  const seconds = Math.floor(absoluteMs / 1000) % 60;
  const milliseconds = absoluteMs % 1000;
  const secondsWithMilliseconds = clockSecondsFormat.format(
    seconds + milliseconds / 1000,
  );
  const clock =
    hours > 0
      ? `${pad(hours, 2)}:${pad(minutes, 2)}:${secondsWithMilliseconds}`
      : `${pad(minutes, 2)}:${secondsWithMilliseconds}`;

  return `${sign}${clock}`;
}

export function formatActivityDurationMs(
  ms: number,
  formats: ActivityDurationFormats,
): string {
  if (!Number.isFinite(ms) || ms < 0) {
    return "—";
  }
  if (ms < 1000) {
    return `${formats.integer.format(ms)}ms`;
  }
  const seconds = ms / 1000;
  if (seconds < 60) {
    return `${formats.oneDecimal.format(seconds)}s`;
  }
  const minutes = Math.floor(seconds / 60);
  const remainingSeconds = Math.round(seconds % 60);
  return `${formats.integer.format(minutes)}m ${formats.integer.format(
    remainingSeconds,
  )}s`;
}

/**
 * Format an event timestamp and, when available, its offset from run start.
 * The offset uses a signed race-timing style so events before the recorded
 * start remain distinguishable too. Takes `clockTimeMsFormat$` and
 * `clockSecondsFormat$`.
 */
export function formatActivityEventTime(
  timestamp: string,
  clockTimeFormat: Intl.DateTimeFormat,
  clockSecondsFormat: Intl.NumberFormat,
  startedAt?: string | null,
): string {
  const formatted = formatActivityClockTime(timestamp, clockTimeFormat);
  const eventDate = parseTimestamp(timestamp);
  const startDate = parseTimestamp(startedAt);
  if (!eventDate || !startDate) {
    return formatted;
  }

  return `${formatted} (${formatSignedElapsedTime(
    eventDate.getTime() - startDate.getTime(),
    clockSecondsFormat,
  )})`;
}

export function formatLogTime(
  createdAt: string,
  clockTimeFormat: Intl.DateTimeFormat,
): string {
  return formatActivityClockTime(createdAt, clockTimeFormat);
}

export function formatDuration(
  startedAt: string | null,
  completedAt: string | null,
  formats: ActivityDurationFormats,
): string | undefined {
  if (!startedAt || !completedAt) {
    return undefined;
  }
  const ms = new Date(completedAt).getTime() - new Date(startedAt).getTime();
  if (!Number.isFinite(ms) || ms < 0) {
    return undefined;
  }
  return formatActivityDurationMs(ms, formats);
}
