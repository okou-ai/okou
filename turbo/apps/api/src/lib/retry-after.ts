function httpDateTimestamp(header: string, current: number): number {
  // HTTP-date permits IMF-fixdate and the two obsolete wire forms. Normalize
  // before parsing so Date.parse cannot admit ISO dates or normalized bad dates.
  const normalized = header
    .replace(
      /^(Sunday|Monday|Tuesday|Wednesday|Thursday|Friday|Saturday), (\d{2}-[A-Z][a-z]{2})-(\d{2}) (\d{2}:\d{2}:\d{2}) GMT$/,
      (
        _match: string,
        weekday: string,
        dayMonth: string,
        year: string,
        time: string,
      ) => {
        const currentYear = new Date(current).getUTCFullYear();
        let fullYear = Math.floor(currentYear / 100) * 100 + Number(year);
        if (fullYear > currentYear + 50) {
          fullYear -= 100;
        } else if (fullYear < currentYear - 50) {
          fullYear += 100;
        }
        return `${weekday.slice(0, 3)}, ${dayMonth.replace("-", " ")} ${fullYear} ${time} GMT`;
      },
    )
    .replace(
      /^(Mon|Tue|Wed|Thu|Fri|Sat|Sun) ([A-Z][a-z]{2}) ( \d|\d{2}) (\d{2}:\d{2}:\d{2}) (\d{4})$/,
      "$1, $3 $2 $5 $4 GMT",
    )
    .replace(/, {2}(\d) /, ", 0$1 ");
  const timestamp = Date.parse(normalized);
  return new Date(timestamp).toUTCString() === normalized
    ? timestamp
    : Number.NaN;
}

/** Parse a provider Retry-After without inventing a deadline for invalid input. */
export function parseRetryAfterDeadline(
  value: string | null,
  current: number,
): number | undefined {
  if (!value || value.length > 128) {
    return undefined;
  }
  const header = value.trim();
  const deadline = /^\d+$/u.test(header)
    ? current + Number(header) * 1000
    : httpDateTimestamp(header, current);
  return Number.isSafeInteger(deadline) &&
    deadline >= current &&
    deadline <= 8_640_000_000_000_000
    ? deadline
    : undefined;
}

const DEFAULT_MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60;

/** Parse a provider Retry-After header into a bounded whole-second delay. */
export function parseRetryAfterSeconds(
  value: string | null,
  current: number,
  maxSeconds = DEFAULT_MAX_RETRY_AFTER_SECONDS,
): number | undefined {
  const deadline = parseRetryAfterDeadline(value, current);
  if (deadline === undefined) {
    return undefined;
  }
  const seconds = Math.ceil((deadline - current) / 1000);
  return seconds <= maxSeconds ? seconds : undefined;
}
