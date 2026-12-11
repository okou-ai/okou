import { builtInGenerationJobs } from "@okouai/db/schema/built-in-generation-job";
import { usageEvent } from "@okouai/db/runtime/usage-event";
import { usageEventHourlyRollup } from "@okouai/db/schema/usage-event-hourly-rollup";
import { command } from "ccstate";
import {
  and,
  asc,
  count,
  eq,
  gte,
  inArray,
  isNotNull,
  isNull,
  lt,
  notExists,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { boolean, int, number, object, string } from "zod";

import {
  parseRawRows,
  pgTimestampWithoutTimezoneToDateSchema,
} from "../../lib/db-raw-rows";
import { logger } from "../../lib/log";
import { timestampWithoutTimeZone } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { recordBillingOperationTimings } from "../external/sandbox-op-log";
import { safeSync, settle } from "../utils";
import { safeSqlStateCode } from "../../lib/pg-errors";

const L = logger("CronCompactUsageEvents");
const USAGE_EVENT_COMPACTION_RAW_SEED_LIMIT = 500;
const event = alias(usageEvent, "event");

interface UsageEventCompactionStats {
  readonly cutoff: string;
  readonly rawSeedLimit: number;
  readonly seededRawRows: number;
  readonly selectedGrains: number;
  readonly probedRawRows: number;
  readonly billingErrorHeldRows: number;
  readonly billingErrorRowsDeleted: number;
  readonly rawRowsDeleted: number;
  readonly hourlyRowsDeleted: number;
  readonly hourlyRowsInserted: number;
  readonly quantity: string;
  readonly creditsCharged: string;
  readonly reconciled: boolean;
  readonly hasMore: boolean;
  readonly lockWaitMs: number;
  readonly durationMs: number;
}

const integerTextSchema = string().regex(/^-?\d+$/);
const safeCountSchema = string()
  .regex(/^\d+$/)
  .transform(Number)
  .pipe(number().int().nonnegative().max(Number.MAX_SAFE_INTEGER));

const cutoffRowSchema = object({
  cutoff: pgTimestampWithoutTimezoneToDateSchema,
});

const holdProbeRowSchema = object({
  probedRawRows: int(),
  billingErrorHeldRows: int(),
});

const billingErrorDeletionRowSchema = object({
  billingErrorRowsDeleted: int(),
});

const compactionRowSchema = object({
  seededRawRows: int(),
  selectedGrains: int(),
  rawRowsDeleted: int(),
  hourlyRowsDeleted: int(),
  hourlyRowsInserted: int(),
  maxGrainSourceRows: safeCountSchema,
  quantity: integerTextSchema,
  creditsCharged: integerTextSchema,
  reconciled: boolean(),
});

// The explicit null order matches a reverse scan of the deployed
// idx_usage_event_processed_org_user index. Eligible rows are always non-null.
const oldestProcessedEventOrder = sql`${asc(event.processedAt)} NULLS FIRST`;

// Processed rows past the cutoff, before the settlement-key hold.
function expiredProcessedPredicate(cutoff: string): SQL {
  return sql`${and(
    eq(event.status, sql`'processed'`),
    isNotNull(event.processedAt),
    lt(event.processedAt, sql`${cutoff}::timestamp`),
  )}`;
}

// Processed rows past the cutoff whose settlement keys are no longer retained.
function expiredRawPredicate(cutoff: string): SQL {
  return sql`${and(
    expiredProcessedPredicate(cutoff),
    // The checkpoint precedes publication of these raw events, so a snapshot
    // seeing an event also sees its retained identity. Do not key this on the
    // provider task: response cleanup must not shorten financial retention.
    // Terminal grace covers stale invocations holding a running job snapshot;
    // completion alone cannot immediately make their old dedup keys deletable.
    notExists(sql`(
      SELECT 1 FROM ${builtInGenerationJobs}
      WHERE ${builtInGenerationJobs.request}->'__openAiImageSettlement'->'usageKeys'
        ? ${event.idempotencyKey}::text
        AND ${or(
          inArray(builtInGenerationJobs.status, ["queued", "running"]),
          gte(builtInGenerationJobs.completedAt, sql`${cutoff}::timestamp`),
        )}
    )`),
  )}`;
}

function eligibleRawPredicate(cutoff: string): SQL {
  return sql`${and(expiredRawPredicate(cutoff), isNull(event.billingError))}`;
}

// A billing error is logged when the row is priced. The row never enters a
// rollup, so it leaves the hot table once the compaction window passes instead
// of staying forever.
function expiredBillingErrorPredicate(cutoff: string): SQL {
  return sql`${and(expiredRawPredicate(cutoff), isNotNull(event.billingError))}`;
}

function rollupGrainColumns(aliasName: string): SQL {
  const source = sql.identifier(aliasName);
  return sql`
    ${source}.processed_hour,
    ${source}.org_id,
    ${source}.user_id,
    ${source}.thread_id,
    ${source}.kind,
    ${source}.provider,
    ${source}.category
  `;
}

function rollupGrainOrder(aliasName: string): SQL {
  const source = sql.identifier(aliasName);
  return sql`
    ${source}.processed_hour ASC,
    ${source}.org_id ASC,
    ${source}.user_id ASC,
    ${source}.thread_id ASC NULLS FIRST,
    ${source}.kind ASC,
    ${source}.provider ASC,
    ${source}.category ASC
  `;
}

function candidateCtes(args: {
  readonly cutoff: string;
  readonly rawSeedLimit: number;
}): SQL {
  return sql`
    raw_seed AS MATERIALIZED (
      SELECT
        event.id,
        event::text AS observed_event,
        date_trunc('hour', event.processed_at)::timestamp AS processed_hour,
        event.org_id,
        event.user_id,
        event.thread_id,
        event.kind,
        event.provider,
        event.category,
        event.quantity,
        COALESCE(event.credits_charged, 0)::bigint AS credits_charged
      FROM ${usageEvent} ${event}
      WHERE ${eligibleRawPredicate(args.cutoff)}
      ORDER BY ${oldestProcessedEventOrder}
      LIMIT ${args.rawSeedLimit}
    ),
    raw_seed_grains AS MATERIALIZED (
      SELECT DISTINCT ${rollupGrainColumns("raw_seed")}
      FROM raw_seed
    ),
    selected_grains AS MATERIALIZED (
      SELECT ${rollupGrainColumns("raw_seed_grains")}
      FROM raw_seed_grains
      ORDER BY ${rollupGrainOrder("raw_seed_grains")}
    )
  `;
}

// Only this bounded raw seed is consumed. Existing hourly fragments are immutable
// here; readers aggregate fragments by their business dimensions. Expanding a
// seed to an entire hour made one busy grain an unbounded transaction.
function consumedSourceCtes(): SQL {
  return sql`
    deleted_raw AS (
      DELETE FROM ${usageEvent} ${event}
      USING raw_seed
      WHERE event.id = raw_seed.id
        AND event.status = 'processed'
        AND event::text = raw_seed.observed_event
      RETURNING raw_seed.*
    ),
    source_facts AS MATERIALIZED (
      SELECT
        ${rollupGrainColumns("deleted_raw")},
        deleted_raw.quantity::numeric AS quantity,
        deleted_raw.credits_charged::numeric AS credits_charged
      FROM deleted_raw
    ),
    consolidated AS MATERIALIZED (
      SELECT
        ${rollupGrainColumns("source_facts")},
        SUM(source_facts.quantity) AS quantity,
        SUM(source_facts.credits_charged) AS credits_charged,
        ${count()} AS source_rows
      FROM source_facts
      GROUP BY ${rollupGrainColumns("source_facts")}
    )
  `;
}

function mutationCtes(): SQL {
  return sql`
    inserted_hourly AS (
      INSERT INTO ${usageEventHourlyRollup} (
        processed_hour,
        org_id,
        user_id,
        thread_id,
        kind,
        provider,
        category,
        quantity,
        credits_charged
      )
      SELECT
        ${rollupGrainColumns("consolidated")},
        consolidated.quantity,
        consolidated.credits_charged
      FROM consolidated
      RETURNING
        processed_hour,
        org_id,
        user_id,
        thread_id,
        kind,
        provider,
        category,
        quantity,
        credits_charged
    )
  `;
}

function rowCountCte(): SQL {
  return sql`
    row_counts AS (
      SELECT
        (SELECT ${count()}::int FROM raw_seed) AS seeded_raw_rows,
        (SELECT ${count()}::int FROM selected_grains) AS selected_grains,
        (SELECT ${count()}::int FROM deleted_raw) AS raw_rows_deleted,
        0::int AS hourly_rows_deleted,
        (SELECT ${count()}::int FROM inserted_hourly) AS hourly_rows_inserted
    )
  `;
}

function productTotalCtes(): SQL {
  return sql`
    source_totals AS (
      SELECT
        COALESCE(SUM(quantity), 0)::numeric AS quantity,
        COALESCE(SUM(credits_charged), 0)::numeric AS credits_charged
      FROM source_facts
    ),
    inserted_totals AS (
      SELECT
        COALESCE(SUM(quantity), 0)::numeric AS quantity,
        COALESCE(SUM(credits_charged), 0)::numeric AS credits_charged
      FROM inserted_hourly
    )
  `;
}

// Reconcile only the bounded rows actually consumed. Each batch appends
// independent fragments at thread/hour grain, which canonical product readers
// aggregate by their business dimensions.
function compactionSummarySelect(): SQL {
  return sql`
    SELECT
      row_counts.seeded_raw_rows AS "seededRawRows",
      row_counts.selected_grains AS "selectedGrains",
      row_counts.raw_rows_deleted AS "rawRowsDeleted",
      row_counts.hourly_rows_deleted AS "hourlyRowsDeleted",
      row_counts.hourly_rows_inserted AS "hourlyRowsInserted",
      COALESCE((SELECT MAX(source_rows) FROM consolidated), 0)::text
        AS "maxGrainSourceRows",
      source_totals.quantity::text AS "quantity",
      source_totals.credits_charged::text AS "creditsCharged",
      (1 / CASE WHEN (
        source_totals.quantity = inserted_totals.quantity
        AND source_totals.credits_charged = inserted_totals.credits_charged
        AND row_counts.selected_grains >= row_counts.hourly_rows_inserted
      ) THEN 1 ELSE 0 END = 1) AS "reconciled"
    FROM source_totals
    CROSS JOIN inserted_totals
    CROSS JOIN row_counts
  `;
}

function compactUsageEventsSql(args: {
  readonly cutoff: string;
  readonly rawSeedLimit: number;
}): SQL {
  return sql`
    WITH
    ${candidateCtes(args)},
    ${consumedSourceCtes()},
    ${mutationCtes()},
    ${rowCountCte()},
    ${productTotalCtes()}
    ${compactionSummarySelect()}
  `;
}

// The oldest expired processed rows, served by the processed_at index. The
// hold probe counts this window and the billing error deletion stays inside
// it, so every deleted error row is first counted as held.
function probeWindowCte(cutoff: string, rawSeedLimit: number): SQL {
  return sql`
    probed AS MATERIALIZED (
      SELECT event.id, event.billing_error
      FROM ${usageEvent} ${event}
      WHERE ${expiredProcessedPredicate(cutoff)}
      ORDER BY ${oldestProcessedEventOrder}
      LIMIT ${rawSeedLimit}
    )`;
}

function compactionHoldProbeSql(cutoff: string, rawSeedLimit: number): SQL {
  return sql`
    WITH ${probeWindowCte(cutoff, rawSeedLimit)}
    SELECT
      ${count()}::int AS "probedRawRows",
      ${count()} FILTER (WHERE billing_error IS NOT NULL)::int AS "billingErrorHeldRows"
    FROM probed
  `;
}

function deleteExpiredBillingErrorEventsSql(
  cutoff: string,
  rawSeedLimit: number,
): SQL {
  return sql`
    WITH ${probeWindowCte(cutoff, rawSeedLimit)},
    deleted AS (
      DELETE FROM ${usageEvent} ${event}
      USING probed
      WHERE event.id = probed.id
        AND probed.billing_error IS NOT NULL
        AND ${expiredBillingErrorPredicate(cutoff)}
      RETURNING event.id
    )
    SELECT ${count()}::int AS "billingErrorRowsDeleted" FROM deleted
  `;
}

const compactUsageEventBatch$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<
    Omit<UsageEventCompactionStats, "durationMs"> & {
      readonly maxGrainSourceRows: number;
    }
  > => {
    const db = set(writeDb$);
    const rawSeedLimit = USAGE_EVENT_COMPACTION_RAW_SEED_LIMIT;
    const lockWaitMs = 0;
    signal.throwIfAborted();

    const cutoffRows = parseRawRows(
      cutoffRowSchema,
      await db.execute(sql`
      SELECT (date_trunc('hour', timezone('UTC', statement_timestamp()))
        - interval '4 days')::timestamp AS cutoff
    `),
    );
    const cutoffDate = cutoffRows[0]?.cutoff;
    if (!cutoffDate) {
      throw new Error("Usage event compaction cutoff query returned no row");
    }
    const cutoff = timestampWithoutTimeZone(cutoffDate);
    const [holdProbe] = parseRawRows(
      holdProbeRowSchema,
      await db.execute(compactionHoldProbeSql(cutoff, rawSeedLimit)),
    );
    if (!holdProbe) {
      throw new Error(
        "Usage event compaction hold probe returned no summary row",
      );
    }
    signal.throwIfAborted();
    const [billingErrorDeletion] = parseRawRows(
      billingErrorDeletionRowSchema,
      await db.execute(
        deleteExpiredBillingErrorEventsSql(cutoff, rawSeedLimit),
      ),
    );
    if (!billingErrorDeletion) {
      throw new Error(
        "Usage event billing error deletion returned no summary row",
      );
    }
    // The runtime count/total guard raises 22012 on failed reconciliation,
    // rolling back every compaction write inside this single statement.
    const query = compactUsageEventsSql({ cutoff, rawSeedLimit });
    const executed = await settle(
      (async () => {
        return parseRawRows(compactionRowSchema, await db.execute(query));
      })(),
    );
    signal.throwIfAborted();
    if (!executed.ok) {
      if (safeSqlStateCode(executed.error) === "22012") {
        // A rejected statement returns no summary; do not invent rolled-back counts.
        L.error("usage event compaction reconciliation failed", {
          cutoff: cutoffDate.toISOString(),
          rawSeedLimit,
        });
        throw new Error("Usage event compaction reconciliation failed");
      }
      throw executed.error;
    }
    const compaction = executed.value[0];
    if (!compaction) {
      throw new Error("Usage event compaction returned no summary row");
    }
    if (!compaction.reconciled) {
      throw new Error("Usage event compaction reconciliation failed");
    }
    signal.throwIfAborted();
    const [remaining] = await db
      .select({ id: event.id })
      .from(event)
      .where(eligibleRawPredicate(cutoff))
      .limit(1);
    signal.throwIfAborted();
    // A full probe window may leave expired billing error rows behind it.
    const hasMoreRaw =
      remaining !== undefined || holdProbe.probedRawRows === rawSeedLimit;

    return {
      cutoff: cutoffDate.toISOString(),
      rawSeedLimit,
      seededRawRows: compaction.seededRawRows,
      selectedGrains: compaction.selectedGrains,
      maxGrainSourceRows: compaction.maxGrainSourceRows,
      probedRawRows: holdProbe.probedRawRows,
      billingErrorHeldRows: holdProbe.billingErrorHeldRows,
      billingErrorRowsDeleted: billingErrorDeletion.billingErrorRowsDeleted,
      rawRowsDeleted: compaction.rawRowsDeleted,
      hourlyRowsDeleted: compaction.hourlyRowsDeleted,
      hourlyRowsInserted: compaction.hourlyRowsInserted,
      quantity: compaction.quantity,
      creditsCharged: compaction.creditsCharged,
      reconciled: compaction.reconciled,
      hasMore: hasMoreRaw,
      lockWaitMs,
    };
  },
);

export const compactUsageEvents$ = command(
  async ({ set }, signal: AbortSignal): Promise<UsageEventCompactionStats> => {
    const startedAt = performance.now();
    const { maxGrainSourceRows, ...batch } = await set(
      compactUsageEventBatch$,
      signal,
    );

    const stats = {
      ...batch,
      durationMs: Math.round(performance.now() - startedAt),
    };
    const logicalInputRows = stats.rawRowsDeleted + stats.hourlyRowsDeleted;
    // The batch has committed; telemetry failure cannot make its response
    // ambiguous. Cancellation still propagates via safeSync.
    safeSync(() => {
      recordBillingOperationTimings([
        {
          actionType: "api_billing_usage_compaction_batch",
          durationMs: stats.durationMs,
          success: true,
          dimensions: {
            raw_seed_limit: stats.rawSeedLimit,
            seeded_raw_rows: stats.seededRawRows,
            selected_grains: stats.selectedGrains,
            raw_rows_deleted: stats.rawRowsDeleted,
            hourly_rows_deleted: stats.hourlyRowsDeleted,
            hourly_rows_inserted: stats.hourlyRowsInserted,
            billing_error_held_rows: stats.billingErrorHeldRows,
            billing_error_rows_deleted: stats.billingErrorRowsDeleted,
            logical_input_rows: logicalInputRows,
            max_grain_source_rows: maxGrainSourceRows,
            logical_compression_ratio:
              stats.hourlyRowsInserted === 0
                ? null
                : logicalInputRows / stats.hourlyRowsInserted,
            has_more: stats.hasMore,
          },
        },
        {
          actionType: "api_billing_usage_compaction_lock_wait",
          durationMs: stats.lockWaitMs,
          success: true,
        },
      ]);
    });
    return stats;
  },
);
