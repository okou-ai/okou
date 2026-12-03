import { backgroundJobs } from "@okouai/db/schema/background-job";
import { dailyCheckIns } from "@okouai/db/schema/daily-check-in";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { v5 as uuidV5 } from "uuid";
import { env } from "../../lib/env";
import { marketingRewardCheckinEventSchema } from "../../lib/marketing-reward-events";
import { writeDb$ } from "../external/db";
import {
  MARKETING_REWARD_CHECKIN_EVENT_HANDLER_VERSION,
  MARKETING_REWARD_EVENT_JOB_KIND,
} from "./marketing-reward-event-publication";

const checkinNamespace = "138d466f-471c-4b24-9611-d223ef2cac62";

function checkinRequestId(userId: string, day: string): string {
  return uuidV5(JSON.stringify([env("ENV"), userId, day]), checkinNamespace);
}

/** Only the authenticated check-in action records a request, independently of its funding. */
export const recordDailyCheckin$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestedAt: Date;
      readonly useApp: boolean;
    },
    signal: AbortSignal,
  ) => {
    const occurredAt = args.requestedAt.toISOString();
    const day = occurredAt.slice(0, 10);
    const environment = env("ENV");
    const id = checkinRequestId(args.userId, day);
    const input = marketingRewardCheckinEventSchema.parse({
      version: 5,
      id,
      environment,
      type: "checkin.requested",
      occurredAt,
      orgId: args.orgId,
      userId: args.userId,
    });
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
    const native = args.useApp ? sql`NOT EXISTS (${legacyClaim})` : sql`false`;
    // Reserve the original request UUID even for a native check-in. A previous API
    // binary retrying in another workspace will recover this exact identity and org.
    // Native rows are terminal at creation, so the legacy delivery worker skips them.
    const first = db.$with("first_checkin_request").as(
      db
        .insert(backgroundJobs)
        .values({
          id,
          kind: MARKETING_REWARD_EVENT_JOB_KIND,
          handlerVersion: MARKETING_REWARD_CHECKIN_EVENT_HANDLER_VERSION,
          userId: args.userId,
          orgId: args.orgId,
          input,
          checkpoint: sql`CASE WHEN ${native} THEN '{"dailyCheckinSource":"app"}'::jsonb ELSE '{}'::jsonb END`,
          status: sql`CASE WHEN ${native} THEN 'completed' ELSE 'pending' END`,
          completedAt: sql`CASE WHEN ${native} THEN ${sql.param(args.requestedAt, backgroundJobs.completedAt)}::timestamp ELSE NULL END`,
        })
        .onConflictDoUpdate({
          target: backgroundJobs.id,
          set: { id: sql`${backgroundJobs.id}` },
        })
        .returning(),
    );
    const completed = db.$with("recorded_checkin").as(
      db
        .insert(dailyCheckIns)
        .values({
          userId: args.userId,
          utcDay: day,
          requestId: id,
          orgId: sql`COALESCE((${legacyClaim}), (SELECT ${first.orgId} FROM ${first}))`,
          source: sql`CASE WHEN (SELECT ${first.checkpoint}->>'dailyCheckinSource' FROM ${first})='app' THEN 'app' ELSE 'legacy' END`,
        })
        .onConflictDoUpdate({
          target: [dailyCheckIns.userId, dailyCheckIns.utcDay],
          set: { source: sql`${dailyCheckIns.source}` },
        })
        .returning({ source: dailyCheckIns.source }),
    );
    const [job] = await db
      .with(first, completed)
      .select({
        id: first.id,
        kind: first.kind,
        handlerVersion: first.handlerVersion,
        userId: first.userId,
        orgId: first.orgId,
        input: first.input,
        source: completed.source,
      })
      .from(first)
      .crossJoin(completed);
    signal.throwIfAborted();
    if (!job) {
      throw new Error("Check-in request was not persisted");
    }
    const request = marketingRewardCheckinEventSchema.parse(job.input);
    if (
      job.kind !== MARKETING_REWARD_EVENT_JOB_KIND ||
      job.handlerVersion !== request.version ||
      job.id !== request.id ||
      request.id !== id ||
      job.userId !== request.userId ||
      request.userId !== args.userId ||
      job.orgId !== request.orgId ||
      request.environment !== environment ||
      request.occurredAt.slice(0, 10) !== day
    ) {
      throw new Error("Check-in request does not match its durable owner");
    }
    return { request, source: job.source };
  },
);
