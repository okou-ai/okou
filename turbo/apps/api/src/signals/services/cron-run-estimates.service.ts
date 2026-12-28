import { chatThreadRunEstimateSchema } from "@okouai/api-contracts/contracts/chat-threads";
import {
  calibrateRunEstimate,
  INITIAL_RUN_ESTIMATE_RATES,
  RUN_ESTIMATE_BASELINE,
  RUN_ESTIMATE_HISTORY_DAYS,
  type RunEstimateSample,
  summarizeRunEstimateComplexity,
  weeklyPresentationTiming,
} from "@okouai/core/run-estimate";
import { isStaffOrg } from "@okouai/core/staff-org";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import {
  presentationTimings,
  runEstimateOutcomes,
  runEstimateParameters,
  runEstimates,
} from "@okouai/db/schema/run-estimate";
import { command } from "ccstate";
import {
  and,
  desc,
  eq,
  exists,
  gt,
  gte,
  isNotNull,
  isNull,
  like,
  lt,
  max,
  ne,
  or,
  sql,
  sum,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";

import {
  pgBooleanDecoder,
  pgInt8ToSafeIntegerDecoder,
  pgIntegerDecoder,
} from "../../lib/db-structured-result";
import { now } from "../../lib/time";
import { writeDb$ } from "../external/db";

const DAY_MS = 24 * 60 * 60 * 1000;
const completed = alias(chatEvents, "completed");
const steering = alias(chatEvents, "steering");
const laterUsage = alias(usageEvent, "later_usage");

/** Stay within the four-day raw ledger window. A run started before that
 * boundary could have already lost some of its charges to hourly rollups. */
export const reconcileRunEstimates$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const cutoff = new Date(now() - 4 * DAY_MS);
    const steered = exists(
      db
        .select({ id: steering.id })
        .from(steering)
        .where(
          and(
            eq(steering.runId, runEstimates.runId),
            eq(steering.eventType, "input.prompt"),
            ne(steering.id, runEstimates.runId),
          ),
        ),
    );
    const moreCharges = exists(
      db
        .select({ id: laterUsage.id })
        .from(laterUsage)
        .where(
          and(
            eq(laterUsage.runId, runEstimates.runId),
            gt(laterUsage.processedAt, runEstimateOutcomes.settledAt),
          ),
        ),
    );

    const settled = db
      .select({
        runId: runEstimates.runId,
        completedAt: completed.createdAt,
        settledAt: max(usageEvent.processedAt)
          .mapWith(usageEvent.createdAt)
          .as("settled_at"),
        actualSeconds:
          sql`round(extract(epoch from (${completed.createdAt} - ${chatEvents.createdAt})))::int`
            .mapWith(pgIntegerDecoder)
            .as("actual_seconds"),
        actualCredits: sql`${sum(usageEvent.creditsCharged)}::bigint`
          .mapWith(pgInt8ToSafeIntegerDecoder)
          .as("actual_credits"),
        imageCredits:
          sql`coalesce(${sum(usageEvent.creditsCharged)} filter (where ${eq(usageEvent.kind, "image")}), 0)::bigint`
            .mapWith(pgInt8ToSafeIntegerDecoder)
            .as("image_credits"),
        steered: steered.mapWith(pgBooleanDecoder).as("steered"),
      })
      .from(runEstimates)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.id, runEstimates.runId),
          eq(chatEvents.runId, runEstimates.runId),
          eq(chatEvents.chatThreadId, runEstimates.chatThreadId),
          eq(chatEvents.eventType, "input.prompt"),
        ),
      )
      .innerJoin(
        completed,
        and(
          eq(completed.runId, runEstimates.runId),
          eq(completed.chatThreadId, runEstimates.chatThreadId),
          eq(completed.eventType, "run.completed"),
        ),
      )
      .innerJoin(
        usageEvent,
        and(
          eq(usageEvent.runId, runEstimates.runId),
          eq(usageEvent.orgId, runEstimates.orgId),
          eq(usageEvent.userId, runEstimates.userId),
        ),
      )
      .leftJoin(activeAgentRuns, eq(activeAgentRuns.runId, runEstimates.runId))
      .leftJoin(
        runEstimateOutcomes,
        eq(runEstimateOutcomes.runId, runEstimates.runId),
      )
      .where(
        and(
          gte(runEstimates.createdAt, cutoff),
          gte(chatEvents.createdAt, cutoff),
          gte(completed.createdAt, chatEvents.createdAt),
          isNull(activeAgentRuns.runId),
          or(isNull(runEstimateOutcomes.runId), moreCharges),
        ),
      )
      .groupBy(runEstimates.runId, completed.createdAt, chatEvents.createdAt)
      .having(
        sql`bool_and(${and(
          eq(usageEvent.status, "processed"),
          isNotNull(usageEvent.processedAt),
          isNotNull(usageEvent.creditsCharged),
          isNull(usageEvent.billingError),
          isNotNull(usageEvent.threadId),
          eq(usageEvent.threadId, runEstimates.chatThreadId),
        )})`,
      );

    const result = await db
      .insert(runEstimateOutcomes)
      .select(settled)
      .onConflictDoUpdate({
        target: runEstimateOutcomes.runId,
        set: {
          settledAt: sql`excluded.settled_at`,
          actualCredits: sql`excluded.actual_credits`,
          imageCredits: sql`excluded.image_credits`,
        },
        setWhere: sql`${runEstimateOutcomes.settledAt} < excluded.settled_at`,
      });
    signal.throwIfAborted();
    return { reconciled: result.rowCount ?? 0 };
  },
);

/** Use complete UTC days so retries compare the same training and holdout windows. */
export const calibrateRunEstimates$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const end = Math.floor(now() / DAY_MS) * DAY_MS;
    const historyStart = new Date(end - RUN_ESTIMATE_HISTORY_DAYS * DAY_MS);
    const asOf = new Date(end).toISOString().slice(0, 10);
    const rows = await db
      .select({
        orgId: runEstimates.orgId,
        kind: runEstimates.kind,
        paramsVersion: runEstimates.paramsVersion,
        researchComplexity: runEstimates.researchComplexity,
        productionComplexity: runEstimates.productionComplexity,
        estimatedSeconds: runEstimates.estimatedSeconds,
        estimatedSecondsLow: runEstimates.estimatedSecondsLow,
        estimatedSecondsHigh: runEstimates.estimatedSecondsHigh,
        estimatedCredits: runEstimates.estimatedCredits,
        pages: runEstimates.pages,
        images: runEstimates.images,
        completedAt: runEstimateOutcomes.completedAt,
        actualSeconds: runEstimateOutcomes.actualSeconds,
        actualCredits: runEstimateOutcomes.actualCredits,
        imageCredits: runEstimateOutcomes.imageCredits,
      })
      .from(runEstimateOutcomes)
      .innerJoin(
        runEstimates,
        eq(runEstimates.runId, runEstimateOutcomes.runId),
      )
      .where(
        and(
          gte(runEstimateOutcomes.completedAt, historyStart),
          lt(runEstimateOutcomes.completedAt, new Date(end)),
          eq(runEstimateOutcomes.steered, false),
          or(
            eq(runEstimates.paramsVersion, RUN_ESTIMATE_BASELINE),
            like(runEstimates.paramsVersion, `${RUN_ESTIMATE_BASELINE}/%`),
          ),
        ),
      );
    signal.throwIfAborted();
    const samples = rows.filter((row) => {
      return !isStaffOrg(row.orgId);
    });
    await db
      .insert(presentationTimings)
      .values({ asOf, ...weeklyPresentationTiming(samples, end) })
      .onConflictDoNothing();
    signal.throwIfAborted();
    const published = await db
      .selectDistinctOn([runEstimateParameters.kind])
      .from(runEstimateParameters)
      .where(eq(runEstimateParameters.baseline, RUN_ESTIMATE_BASELINE))
      .orderBy(runEstimateParameters.kind, desc(runEstimateParameters.asOf));
    signal.throwIfAborted();

    const updates = [];
    for (const kind of chatThreadRunEstimateSchema.shape.kind.options) {
      const current = published.find((row) => {
        return row.kind === kind;
      });
      if (current?.asOf === asOf) {
        continue;
      }
      const kindSamples: RunEstimateSample[] = [];
      for (const row of samples) {
        if (row.kind === kind) {
          kindSamples.push({ ...row, kind });
        }
      }
      const update = calibrateRunEstimate(
        current ?? INITIAL_RUN_ESTIMATE_RATES[kind],
        kindSamples,
        end,
      );
      if (update) {
        updates.push({
          kind,
          asOf,
          baseline: RUN_ESTIMATE_BASELINE,
          ...update,
        });
      }
    }
    const activated = updates.length
      ? await db
          .insert(runEstimateParameters)
          .values(updates)
          .onConflictDoNothing()
          .returning({ kind: runEstimateParameters.kind })
      : [];
    signal.throwIfAborted();

    // Keep the widest window even when a shorter one won or no rates changed.
    const deleted = await db
      .delete(runEstimateOutcomes)
      .where(lt(runEstimateOutcomes.completedAt, historyStart));
    signal.throwIfAborted();
    return {
      samples: samples.length,
      dailyComplexity: summarizeRunEstimateComplexity(samples, end),
      deletedOutcomes: deleted.rowCount ?? 0,
      updatedKinds: activated.map((row) => {
        return row.kind;
      }),
    };
  },
);
