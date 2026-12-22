import {
  getStartedTaskFacts,
  getStartedTaskArchive,
} from "@okouai/db/schema/get-started-task";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { command } from "ccstate";
import { sql } from "drizzle-orm";
import { object } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { getStartedTaskSourceEventSchema } from "../../lib/get-started-task-events";
import { writeDb$ } from "../external/db";
import { publishGetStartedProgressChanged$ } from "../external/realtime";
import { settle } from "../utils";
import { LEGACY_TASK_EVENT_JOB_KIND } from "./legacy-task-job-kinds";

/** The page limit applies to the original primary-key scan, including unrelated jobs.
 * Previously acknowledged events are for display only and never enter the financial feed.
 * Finish the retained cursor once, then stop. New product transitions write facts directly.
 */
export const archiveGetStartedTaskHistory$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    await db
      .insert(getStartedTaskArchive)
      .values({ singleton: true })
      .onConflictDoNothing();
    signal.throwIfAborted();
    await db.execute(sql`WITH cursor AS MATERIALIZED (
    SELECT after_id FROM ${getStartedTaskArchive} WHERE singleton AND available_at<=now() FOR UPDATE SKIP LOCKED
  ), page AS MATERIALIZED (
    SELECT b.id,b.kind,b.status,b.checkpoint,b.org_id,b.user_id,b.input FROM cursor
    CROSS JOIN LATERAL (SELECT * FROM ${backgroundJobs} WHERE id>COALESCE(cursor.after_id,'00000000-0000-0000-0000-000000000000'::uuid)
      ORDER BY id LIMIT 500) b
  ), retained AS (
    INSERT INTO ${getStartedTaskFacts}(id,org_id,user_id,input,source)
    SELECT id,org_id,COALESCE(input->>'creatorUserId',user_id),input,'history' FROM page
      WHERE kind=${LEGACY_TASK_EVENT_JOB_KIND} AND status='completed' AND checkpoint ? 'receipt'
        AND input->>'version' IN ('1','2','3','4','6') AND input->>'id'=id::text
      ON CONFLICT (id) DO NOTHING
  ), tail AS (SELECT (SELECT id FROM page ORDER BY id DESC LIMIT 1) AS last_id, (SELECT count(*) FROM page)<500 AS done)
  UPDATE ${getStartedTaskArchive} SET after_id=CASE WHEN done THEN NULL ELSE last_id END,
    available_at=CASE WHEN done THEN 'infinity'::timestamp ELSE now() END
    FROM cursor,tail WHERE singleton`);
    signal.throwIfAborted();
  },
);
const loadTaskRefresh$ = command(
  async ({ set }, eventId: string, signal: AbortSignal) => {
    const [row] = parseRawRows(
      object({ input: getStartedTaskSourceEventSchema }),
      await set(writeDb$).execute(sql`
        SELECT input FROM ${getStartedTaskFacts} WHERE id=${eventId}::uuid
        UNION ALL SELECT input FROM ${backgroundJobs} WHERE id=${eventId}::uuid AND kind=${LEGACY_TASK_EVENT_JOB_KIND}
        LIMIT 1`),
    );
    signal.throwIfAborted();
    if (!row) {
      return;
    }
    const event = row.input;
    const orgReward = event.type === "slack.oauth-authorized";
    return {
      orgId: event.orgId,
      rewardTarget: orgReward ? ("org" as const) : ("user" as const),
      beneficiaryUserId: orgReward
        ? null
        : "creatorUserId" in event
          ? event.creatorUserId
          : event.userId,
    };
  },
);

/** An invalidation can be replayed. A rejected publish cannot be receipted. */
export const publishGetStartedTaskRefresh$ = command(
  async ({ set }, eventId: string, signal: AbortSignal) => {
    const target = await set(loadTaskRefresh$, eventId, signal);
    if (target) {
      await set(publishGetStartedProgressChanged$, target, signal);
      signal.throwIfAborted();
    }
  },
);

/** Other callers still deliver their refresh on a best-effort basis. */
export const refreshGetStartedTask$ = command(
  async ({ set }, eventId: string, signal: AbortSignal) => {
    const target = await set(loadTaskRefresh$, eventId, signal);
    if (target) {
      await settle(
        set(publishGetStartedProgressChanged$, target, signal),
        signal,
      );
    }
  },
);
