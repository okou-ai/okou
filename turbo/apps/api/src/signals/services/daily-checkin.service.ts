import { dailyCheckIns } from "@okouai/db/schema/daily-check-in";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { command } from "ccstate";
import { and, eq, exists, sql } from "drizzle-orm";
import { v5 as uuidV5 } from "uuid";
import { env } from "../../lib/env";
import { writeDb$ } from "../external/db";

const checkinNamespace = "138d466f-471c-4b24-9611-d223ef2cac62";

/** The daily row owns the request identity and first workspace, independently of funding. */
export const recordDailyCheckin$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestedAt: Date;
    },
    signal: AbortSignal,
  ) => {
    const day = args.requestedAt.toISOString().slice(0, 10);
    const id = uuidV5(
      JSON.stringify([env("ENV"), args.userId, day]),
      checkinNamespace,
    );
    const db = set(writeDb$);
    const legacyClaim = db
      .select({ orgId: getStartedClaims.orgId })
      .from(getStartedClaims)
      .where(
        and(
          eq(getStartedClaims.actorUserId, args.userId),
          eq(getStartedClaims.questKey, "checkin"),
          eq(getStartedClaims.sourceKey, day),
        ),
      );
    const [recorded] = await db
      .insert(dailyCheckIns)
      .values({
        userId: args.userId,
        utcDay: day,
        requestId: id,
        orgId: sql`COALESCE((${legacyClaim}), ${args.orgId})`,
        source: sql`CASE WHEN ${exists(legacyClaim)} THEN 'legacy' ELSE 'app' END`,
      })
      .onConflictDoUpdate({
        target: [dailyCheckIns.userId, dailyCheckIns.utcDay],
        set: { source: sql`${dailyCheckIns.source}` },
      })
      .returning({
        requestId: dailyCheckIns.requestId,
        source: dailyCheckIns.source,
      });
    signal.throwIfAborted();
    if (!recorded) {
      throw new Error("Check-in request was not persisted");
    }
    return recorded;
  },
);
