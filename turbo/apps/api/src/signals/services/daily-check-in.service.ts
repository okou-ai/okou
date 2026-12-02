import { backgroundJobs } from "@okouai/db/schema/background-job";
import { dailyCheckIns } from "@okouai/db/schema/daily-check-in";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import type { DailyCheckinStatus } from "@okouai/api-contracts/contracts/get-started";
import { command } from "ccstate";
import { and, desc, eq, lte, sql } from "drizzle-orm";
import { db$, writeDb$ } from "../external/db";
import { checkinRequestId } from "./marketing-reward-checkin.service";

interface CheckinDay {
  userId: string;
  orgId: string;
  day: string;
}

/** Both writers reserve the same day. An older outbox or receipt already owns settlement. */
export const reserveDailyCheckin$ = command(
  async ({ set }, input: CheckinDay, useApp: boolean, signal: AbortSignal) => {
    const { userId, orgId, day } = input;
    const db = set(writeDb$);
    const requestId = checkinRequestId(userId, day);
    const oldRequest = db
      .select({ orgId: backgroundJobs.orgId })
      .from(backgroundJobs)
      .where(eq(backgroundJobs.id, requestId));
    const oldClaim = db
      .select({ orgId: getStartedClaims.orgId })
      .from(getStartedClaims)
      .where(
        and(
          eq(getStartedClaims.actorUserId, userId),
          eq(getStartedClaims.questKey, "checkin"),
          eq(getStartedClaims.sourceKey, day),
        ),
      );
    const [owner] = await db
      .insert(dailyCheckIns)
      .values({
        requestId,
        userId,
        orgId: sql`COALESCE((${oldRequest}), (${oldClaim}), ${orgId})`,
        utcDay: day,
        source: useApp
          ? sql`CASE WHEN EXISTS (${oldRequest}) OR EXISTS (${oldClaim}) THEN 'legacy' ELSE 'app' END`
          : "legacy",
      })
      .onConflictDoUpdate({
        target: [dailyCheckIns.userId, dailyCheckIns.utcDay],
        set: { source: sql`${dailyCheckIns.source}` },
      })
      .returning({ source: dailyCheckIns.source, orgId: dailyCheckIns.orgId });
    signal.throwIfAborted();
    if (!owner) {
      throw new Error("Missing daily check-in");
    }
    return owner;
  },
);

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
