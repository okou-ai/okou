import { usageEvent } from "@okouai/db/runtime/usage-event";
import { usageEventHourlyRollup } from "@okouai/db/schema/usage-event-hourly-rollup";
import { and, eq, gte, isNotNull, lt, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";

import { pgInt8ToSafeIntegerDecoder } from "../../lib/db-structured-result";

const FINALIZED_USAGE_RELATION_ALIAS = "finalized_usage";

interface FinalizedUsageBounds {
  readonly start?: Date;
  readonly end?: Date;
}

/** Read finalized raw and hourly usage with the originally recorded credit charge. */
export function buildFinalizedUsageRelation(bounds?: FinalizedUsageBounds) {
  const queryBuilder = new QueryBuilder();
  const rawRows = queryBuilder
    .select({
      processedHour: sql`date_trunc('hour', ${usageEvent.processedAt})`
        .mapWith(usageEvent.processedAt)
        .as("processed_hour"),
      activityAt: sql`${usageEvent.processedAt}`
        .mapWith(usageEvent.createdAt)
        .as("activity_at"),
      orgId: usageEvent.orgId,
      userId: usageEvent.userId,
      threadId: usageEvent.threadId,
      kind: usageEvent.kind,
      provider: usageEvent.provider,
      category: usageEvent.category,
      quantity: usageEvent.quantity,
      creditsCharged: sql`COALESCE(${usageEvent.creditsCharged}, 0)::bigint`
        .mapWith(pgInt8ToSafeIntegerDecoder)
        .as("credits_charged"),
    })
    .from(usageEvent)
    .where(
      and(
        eq(usageEvent.status, "processed"),
        isNotNull(usageEvent.processedAt),
        bounds?.start ? gte(usageEvent.processedAt, bounds.start) : undefined,
        bounds?.end ? lt(usageEvent.processedAt, bounds.end) : undefined,
      ),
    );
  const hourlyRows = queryBuilder
    .select({
      processedHour: usageEventHourlyRollup.processedHour,
      activityAt: sql`${usageEventHourlyRollup.processedHour}`
        .mapWith(usageEvent.createdAt)
        .as("activity_at"),
      orgId: usageEventHourlyRollup.orgId,
      userId: usageEventHourlyRollup.userId,
      threadId: usageEventHourlyRollup.threadId,
      kind: usageEventHourlyRollup.kind,
      provider: usageEventHourlyRollup.provider,
      category: usageEventHourlyRollup.category,
      quantity: usageEventHourlyRollup.quantity,
      creditsCharged: usageEventHourlyRollup.creditsCharged,
    })
    .from(usageEventHourlyRollup)
    .where(
      and(
        bounds?.start
          ? gte(usageEventHourlyRollup.processedHour, bounds.start)
          : undefined,
        bounds?.end
          ? lt(usageEventHourlyRollup.processedHour, bounds.end)
          : undefined,
      ),
    );

  return rawRows.unionAll(hourlyRows).as(FINALIZED_USAGE_RELATION_ALIAS);
}

export type FinalizedUsageRelation = ReturnType<
  typeof buildFinalizedUsageRelation
>;
