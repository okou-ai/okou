import { xResourceReads } from "@okouai/db/schema/x-resource-usage";
import { command } from "ccstate";
import { and, asc, lt, sql } from "drizzle-orm";

import { writeDb$ } from "../external/db";
import { xResourceClockQuery } from "./x-resource-usage-lifecycle";

const DELETE_BATCH_SIZE = 1000;

export const cleanupXResourceReads$ = command(
  async ({ set }, signal: AbortSignal): Promise<number> => {
    const db = set(writeDb$);
    signal.throwIfAborted();
    // Admission is limited to today and yesterday. Sample the database clock
    // before selecting keys; delayed cleanup never extends that admission window.
    const [clock] = await db.select().from(xResourceClockQuery());
    signal.throwIfAborted();
    if (!clock) {
      throw new Error("X resource database clock returned no row");
    }
    const yesterday = new Date(clock.at);
    yesterday.setUTCDate(yesterday.getUTCDate() - 1);
    const cutoff = yesterday.toISOString().slice(0, 10);
    // One bounded statement: never hold locks across reads and writes. Repeat
    // the day predicate so a changed row cannot be deleted on stale eligibility;
    // the full primary key keeps the delete confined to the selected rows.
    const expiredKeys = db
      .select({
        utcDay: xResourceReads.utcDay,
        resourceType: xResourceReads.resourceType,
        resourceId: xResourceReads.resourceId,
      })
      .from(xResourceReads)
      .where(lt(xResourceReads.utcDay, cutoff))
      .orderBy(
        asc(xResourceReads.utcDay),
        asc(xResourceReads.resourceType),
        asc(xResourceReads.resourceId),
      )
      .limit(DELETE_BATCH_SIZE);
    const { rowCount } = await db
      .delete(xResourceReads)
      .where(
        and(
          lt(xResourceReads.utcDay, cutoff),
          sql`(${xResourceReads.utcDay}, ${xResourceReads.resourceType}, ${xResourceReads.resourceId}) IN (${expiredKeys})`,
        ),
      );
    // A cancellation after this single statement has committed can still be
    // reported to the caller; a retry is idempotent and drains the next batch.
    signal.throwIfAborted();
    return rowCount ?? 0;
  },
);
