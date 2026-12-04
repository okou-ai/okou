import { object } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { command } from "ccstate";
import { env } from "../../lib/env";
import {
  marketingRewardEventHash,
  marketingRewardEventReceiptSchema,
  marketingRewardSourceEventSchema,
  type MarketingRewardSourceEvent,
} from "../../lib/marketing-reward-events";
import { nowDate } from "../../lib/time";
import { backgroundJobs } from "@okouai/db/schema/background-job";
import {
  getStartedTaskFacts,
  getStartedTaskArchive,
} from "@okouai/db/schema/get-started-task";
import { sql } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { publishMarketingRewardProjection } from "../external/realtime";
import { settle } from "../utils";
import {
  claimBackgroundJob$,
  transitionBackgroundJob$,
} from "./background-job-command.service";
import {
  MARKETING_REWARD_EVENT_JOB_KIND,
  MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION,
} from "./marketing-reward-event-publication";

import {
  ATOM_WORKFLOW_EVENT_JOB_KIND,
  atomWorkflowEventJobId,
} from "./workflow-reward-source-publication";

interface EventDestination {
  readonly kind: typeof ATOM_WORKFLOW_EVENT_JOB_KIND;
  readonly url: URL;
  readonly secret: string;
}

export function atomWorkflowEventDestination(): EventDestination | undefined {
  const origin = env("ATOM_WORKFLOW_EVENTS_ORIGIN");
  const secret = env("ATOM_WORKFLOW_EVENTS_SECRET");
  if (origin && secret) {
    return {
      kind: ATOM_WORKFLOW_EVENT_JOB_KIND,
      url: new URL("/api/internal/workflow-events", origin),
      secret,
    };
  }
  return undefined;
}

const requestEventReceipt$ = command(
  async (
    _,
    args: {
      readonly event: MarketingRewardSourceEvent;
      readonly destination: EventDestination;
    },
    signal: AbortSignal,
  ) => {
    const { event } = args;
    const response = await fetch(args.destination.url, {
      method: "POST",
      redirect: "error",
      headers: {
        authorization: `Bearer ${args.destination.secret}`,
        "content-type": "application/json",
      },
      body: JSON.stringify(event),
      signal,
    });
    signal.throwIfAborted();
    if (response.status !== 200) {
      throw new Error("Event destination did not acknowledge storage");
    }
    const receipt = marketingRewardEventReceiptSchema.parse(
      await response.json(),
    );
    signal.throwIfAborted();
    if (
      receipt.eventId !== event.id ||
      receipt.environment !== event.environment ||
      receipt.hash !== marketingRewardEventHash(event)
    ) {
      throw new Error("Event receipt does not match the fact");
    }
    return receipt;
  },
);

const deliverEventVersion$ = command(
  async (
    { set },
    args: {
      readonly destination: EventDestination;
      readonly handlerVersion: 1 | 2 | 3 | 4 | 5 | 6;
      readonly jobId?: string;
      readonly maxJobs?: number;
    },
    signal: AbortSignal,
  ): Promise<{ readonly processed: number }> => {
    let processed = 0;
    while (processed < (args.maxJobs ?? 10)) {
      const job = await set(
        claimBackgroundJob$,
        {
          kind: args.destination.kind,
          handlerVersion: args.handlerVersion,
          jobId: args.jobId,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!job) {
        break;
      }
      const event = marketingRewardSourceEventSchema.parse(job.input);
      const matchesSource =
        event.type === "workflow.run-completed" &&
        atomWorkflowEventJobId(event.id) === job.id;
      if (
        event.version !== job.handlerVersion ||
        !matchesSource ||
        event.orgId !== job.orgId ||
        event.userId !== job.userId ||
        event.environment !== env("ENV")
      ) {
        throw new Error("Reward source event does not match its durable owner");
      }
      const attempt = await settle(
        set(
          requestEventReceipt$,
          { event, destination: args.destination },
          AbortSignal.any([signal, AbortSignal.timeout(5000)]),
        ),
        signal,
      );
      signal.throwIfAborted();
      processed += 1;
      if (!attempt.ok) {
        // Keep unacknowledged facts recoverable. Never persist provider bodies,
        // credentials or transport errors that could contain sensitive values.
        await set(
          transitionBackgroundJob$,
          job,
          {
            kind: "retry",
            error: "Event destination did not acknowledge storage",
            availableAt: new Date(
              nowDate().getTime() +
                Math.min(
                  15 * 60_000,
                  30_000 * 2 ** Math.min(job.failureCount, 5),
                ),
            ),
          },
          signal,
        );
        signal.throwIfAborted();
        break;
      }
      // Local write failures remain visible. If completion is uncertain, the
      // existing lease recovery sends the same fact and recovers its receipt.
      await set(
        transitionBackgroundJob$,
        job,
        { kind: "complete", checkpoint: { receipt: attempt.value } },
        signal,
      );
      signal.throwIfAborted();
    }
    return { processed };
  },
);

/** The page limit applies to the original primary-key scan, including unrelated jobs.
 * Previously acknowledged events are for display only and never enter the financial feed.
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
    available_at=CASE WHEN done THEN now()+interval '1 day' ELSE now() END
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
      publishMarketingRewardProjection(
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

export const deliverAtomWorkflowEvents$ = command(
  async (
    { set },
    args: { readonly sourceEventId?: string },
    signal: AbortSignal,
  ) => {
    const destination = atomWorkflowEventDestination();
    if (!destination) {
      return { processed: 0 };
    }
    return await set(
      deliverEventVersion$,
      {
        destination,
        handlerVersion: MARKETING_REWARD_WORKFLOW_EVENT_HANDLER_VERSION,
        jobId: args.sourceEventId
          ? atomWorkflowEventJobId(args.sourceEventId)
          : undefined,
      },
      signal,
    );
  },
);
