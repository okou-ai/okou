import { dailyCheckIns } from "@okouai/db/schema/daily-check-in";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import type { DailyCheckinStatus } from "@okouai/api-contracts/contracts/get-started";
import { command } from "ccstate";
import { and, desc, eq, lte, sql } from "drizzle-orm";
import { db$ } from "../external/db";

export const hasAppCheckins$ = command(
  async ({ get }, userId: string, signal: AbortSignal) => {
    const [fact] = await get(db$)
      .select({ source: dailyCheckIns.source })
      .from(dailyCheckIns)
      .where(
        and(eq(dailyCheckIns.userId, userId), eq(dailyCheckIns.source, "app")),
      )
      .limit(1);
    signal.throwIfAborted();
    return Boolean(fact);
  },
);

export const dailyCheckinStatus$ = command(
  async (
    { get },
    userId: string,
    day: string,
    signal: AbortSignal,
  ): Promise<DailyCheckinStatus> => {
    const db = get(db$);
    // Legacy grants exist in the App ledger. Reading them preserves streaks across rollout
    // without publishing old days as reward candidates.
    const days = db
      .select({
        day: sql`${dailyCheckIns.utcDay}::text`
          .mapWith(getStartedClaims.sourceKey)
          .as("day"),
      })
      .from(dailyCheckIns)
      .where(
        and(
          eq(dailyCheckIns.userId, userId),
          eq(dailyCheckIns.source, "app"),
          lte(dailyCheckIns.utcDay, day),
        ),
      )
      .union(
        db
          .select({ day: getStartedClaims.sourceKey })
          .from(getStartedClaims)
          .where(
            and(
              eq(getStartedClaims.actorUserId, userId),
              eq(getStartedClaims.questKey, "checkin"),
              eq(getStartedClaims.status, "granted"),
              lte(getStartedClaims.sourceKey, day),
            ),
          ),
      )
      .as("checkin_days");
    const rows = await db
      .select({ day: days.day })
      .from(days)
      .orderBy(desc(days.day));
    signal.throwIfAborted();
    const checkedInToday = rows[0]?.day === day;
    const cursor = new Date(day + "T00:00:00Z");
    if (!checkedInToday) {
      cursor.setUTCDate(cursor.getUTCDate() - 1);
    }
    let streak = 0;
    for (const row of rows) {
      if (row.day !== cursor.toISOString().slice(0, 10)) {
        break;
      }
      streak++;
      cursor.setUTCDate(cursor.getUTCDate() - 1);
    }
    return { utcDay: day, checkedInToday, streak };
  },
);
