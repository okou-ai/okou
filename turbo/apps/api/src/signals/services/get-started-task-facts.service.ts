import {
  getStartedTaskFacts,
  getStartedTaskArchive,
} from "@okouai/db/schema/get-started-task";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import { command } from "ccstate";
import { sql } from "drizzle-orm";
import { object } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { marketingRewardSourceEventSchema } from "../../lib/marketing-reward-events";
import { writeDb$ } from "../external/db";
import { publishGetStartedProgressChanged } from "../external/realtime";
import { settle } from "../utils";
import { MARKETING_REWARD_EVENT_JOB_KIND } from "./marketing-reward-event-publication";

/** The page limit applies to the original primary-key scan, including unrelated jobs.
 * Previously acknowledged events are for display only and never enter the financial feed.
 * Finish the retained cursor once, then stop. New product transitions write facts directly.
 */
const backfillTaskHistory$ = command(async ({ set }, signal: AbortSignal) => {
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
      WHERE kind=${MARKETING_REWARD_EVENT_JOB_KIND} AND status='completed' AND checkpoint ? 'receipt'
        AND input->>'version' IN ('1','2','3','4','6') AND input->>'id'=id::text
      ON CONFLICT (id) DO NOTHING
  ), tail AS (SELECT (SELECT id FROM page ORDER BY id DESC LIMIT 1) AS last_id, (SELECT count(*) FROM page)<500 AS done)
  UPDATE ${getStartedTaskArchive} SET after_id=CASE WHEN done THEN NULL ELSE last_id END,
    available_at=CASE WHEN done THEN 'infinity'::timestamp ELSE now() END
    FROM cursor,tail WHERE singleton`);
  signal.throwIfAborted();
});
/** Outgoing versions can leave queued facts behind. Keep each original issuer and event ID. */
export const archiveLegacyRewardEvents$ = command(
  async ({ set }, args: { readonly maxJobs?: number }, signal: AbortSignal) => {
    await set(backfillTaskHistory$, signal);
    const db = set(writeDb$);
    const limit = args.maxJobs ?? 25;
    const { rowCount } = await db.execute(sql`WITH candidates AS MATERIALIZED (
    SELECT id, org_id, user_id, input FROM ${backgroundJobs}
    WHERE kind=${MARKETING_REWARD_EVENT_JOB_KIND} AND handler_version BETWEEN 1 AND 6
      AND (status IN ('pending','failed') OR (status='running' AND lease_expires_at<=now()))
    ORDER BY available_at,id LIMIT ${limit} FOR UPDATE SKIP LOCKED
  ), saved AS (
    INSERT INTO ${getStartedTaskFacts} (id,org_id,user_id,input,source)
    SELECT id,org_id,COALESCE(input->>'creatorUserId',user_id),input,'legacy'
    FROM candidates ON CONFLICT(id) DO NOTHING
  ) UPDATE ${backgroundJobs} b SET status='completed',completed_at=now(),updated_at=now(),
      lease_id=NULL,lease_expires_at=NULL,checkpoint=jsonb_build_object('archivedTask',true)
    FROM candidates WHERE b.id=candidates.id`);
    signal.throwIfAborted();
    return { processed: rowCount ?? 0 };
  },
);

/** Product commits are already durable. Refresh the owning App clients directly. */
export const refreshGetStartedTask$ = command(
  async ({ set }, eventId: string, signal: AbortSignal) => {
    const [row] = parseRawRows(
      object({ input: marketingRewardSourceEventSchema }),
      await set(writeDb$).execute(sql`
        SELECT input FROM ${getStartedTaskFacts} WHERE id=${eventId}::uuid
        UNION ALL SELECT input FROM ${backgroundJobs} WHERE id=${eventId}::uuid AND kind=${MARKETING_REWARD_EVENT_JOB_KIND}
        LIMIT 1`),
    );
    signal.throwIfAborted();
    if (!row) {
      return;
    }
    const event = row.input;
    const orgReward = event.type === "slack.oauth-authorized";
    await settle(
      publishGetStartedProgressChanged(
        {
          orgId: event.orgId,
          actorUserId: event.userId,
          rewardTarget: orgReward ? "org" : "user",
          beneficiaryUserId: orgReward
            ? null
            : "creatorUserId" in event
              ? event.creatorUserId
              : event.userId,
        },
        signal,
      ),
      signal,
    );
  },
);
