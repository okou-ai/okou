export function calendarDay(
  date: Date,
  formatter: Intl.DateTimeFormat,
): number {
  const parts = formatter.formatToParts(date);
  const component = (type: "year" | "month" | "day") => {
    return Number(
      parts.find((part) => {
        return part.type === type;
      })!.value,
    );
  };
  // Compare calendar components, not elapsed 24-hour periods across DST.
  return Date.UTC(component("year"), component("month") - 1, component("day"));
}
