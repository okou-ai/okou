import { createHash } from "node:crypto";
import type { proactiveSchedules } from "@okouai/db/schema/proactive-schedule";
import { addCalendarDays, calendarDateInTz } from "./usage-period";
import type { ProactiveScheduleOwner } from "./proactive-member-preferences.service";

/** Stable per-member distribution across platform schedules. */
export function proactiveScheduleOwnerHash(owner: ProactiveScheduleOwner) {
  return Number.parseInt(
    createHash("sha256")
      .update(`${owner.orgId}/${owner.userId}`)
      .digest("hex")
      .slice(0, 8),
    16,
  );
}

/**
 * Morning Brief starts at a stable owner minute from 06:30 to 06:59 local time,
 * so briefs arrive by 07:00 without every owner in a time zone starting at the
 * same instant. The 15-minute shift keeps it at least 15 minutes away from the
 * owner's hourly Proactive Suggestions minute in whole-hour time zones.
 */
export function morningBriefCronExpression(owner: ProactiveScheduleOwner) {
  const minute = 30 + ((proactiveScheduleOwnerHash(owner) + 15) % 30);
  return `${minute} 6 * * *`;
}

/** Suggestions is sharded by owner in UTC, including owners without a timezone. */
export function hourlySuggestionsCron(owner: ProactiveScheduleOwner) {
  return `${proactiveScheduleOwnerHash(owner) % 60} * * * *`;
}

const HOUR_MS = 60 * 60_000;
const DAY_MS = 24 * HOUR_MS;
// Allow for cron lag without slipping a full hourly slot.
const SLOT_MARGIN_MS = 30 * 60_000;

/** Keep the original slots so a manual input can restore service at the next one. */
export function shouldServeProactiveSlot(
  schedule: typeof proactiveSchedules.$inferSelect,
  lastInputAt: Date | null,
  at: Date,
  activityCadence: boolean,
): boolean {
  // The activity query only returns manual inputs in the past seven days.
  if (!lastInputAt) {
    return false;
  }
  const { task, lastRunAt, timezone } = schedule;
  if (!lastRunAt || task === "morning-brief") {
    return true;
  }
  if (task === "learning") {
    if (!activityCadence || lastInputAt > lastRunAt) {
      return true;
    }
    return (
      timezone !== null &&
      calendarDateInTz(at, timezone) >=
        addCalendarDays(calendarDateInTz(lastRunAt, timezone), 3)
    );
  }
  const age = at.getTime() - lastInputAt.getTime();
  if (activityCadence ? age < 3 * HOUR_MS : age <= DAY_MS) {
    return true;
  }
  const interval = age < DAY_MS ? 4 * HOUR_MS : DAY_MS;
  return at.getTime() - lastRunAt.getTime() >= interval - SLOT_MARGIN_MS;
}
