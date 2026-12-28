import { sql } from "drizzle-orm";
import {
  bigint,
  boolean,
  check,
  date,
  index,
  integer,
  pgEnum,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

export const runEstimateComplexity = pgEnum("run_estimate_complexity", [
  "low",
  "medium",
  "high",
]);

/**
 * One launch prediction per Okou Auto artifact Run, including estimates
 * collected for calibration while display is disabled.
 */
export const runEstimates = pgTable(
  "run_estimates",
  {
    runId: uuid("run_id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    chatThreadId: uuid("chat_thread_id").notNull(),
    paramsVersion: text("params_version").notNull(),
    kind: text("kind").notNull(),
    pages: integer("pages"),
    images: integer("images").notNull(),
    researchComplexity: runEstimateComplexity("research_complexity"),
    productionComplexity: runEstimateComplexity("production_complexity"),
    estimatedSeconds: integer("estimated_seconds").notNull(),
    // Nullable for pre-range launches and other artifact kinds.
    estimatedSecondsLow: integer("estimated_seconds_low"),
    estimatedSecondsHigh: integer("estimated_seconds_high"),
    estimatedCredits: integer("estimated_credits").notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("idx_run_estimates_created_at").on(table.createdAt),
      index("idx_run_estimates_chat_thread").on(table.chatThreadId),
      check(
        "run_estimates_kind_check",
        sql`${table.kind} IN ('presentation', 'document', 'report', 'website', 'image')`,
      ),
      check(
        "run_estimates_non_negative_check",
        sql`${table.images} >= 0 AND ${table.estimatedSeconds} > 0 AND ${table.estimatedCredits} >= 0 AND (${table.pages} IS NULL OR ${table.pages} > 0)`,
      ),
    ];
  },
);

/** Preserve the settled totals before per-run ledger entries are compacted. */
export const runEstimateOutcomes = pgTable(
  "run_estimate_outcomes",
  {
    runId: uuid("run_id")
      .primaryKey()
      .references(
        () => {
          return runEstimates.runId;
        },
        { onDelete: "cascade" },
      ),
    completedAt: timestamp("completed_at").notNull(),
    settledAt: timestamp("settled_at").notNull(),
    actualSeconds: integer("actual_seconds").notNull(),
    actualCredits: bigint("actual_credits", { mode: "number" }).notNull(),
    imageCredits: bigint("image_credits", { mode: "number" }).notNull(),
    steered: boolean("steered").notNull(),
  },
  (table) => {
    return [
      index("idx_run_estimate_outcomes_completed_at").on(table.completedAt),
      check(
        "run_estimate_outcomes_totals_check",
        sql`${table.actualSeconds} >= 0 AND ${table.imageCredits} BETWEEN 0 AND ${table.actualCredits}`,
      ),
    ];
  },
);

/** Only improvements are published. Each kind uses its latest row for the current baseline. */
export const runEstimateParameters = pgTable(
  "run_estimate_parameters",
  {
    kind: text("kind").notNull(),
    baseline: text("baseline").notNull(),
    asOf: date("as_of").notNull(),
    secondsPerUnit: integer("seconds_per_unit").notNull(),
    // Excludes image generation charges. Per slide for decks, per run otherwise.
    creditsPerUnit: integer("credits_per_unit").notNull(),
    trainingRuns: integer("training_runs").notNull(),
    validationRuns: integer("validation_runs").notNull(),
  },
  (table) => {
    return [
      primaryKey({ columns: [table.baseline, table.kind, table.asOf] }),
      check(
        "run_estimate_parameters_kind_check",
        sql`${table.kind} IN ('presentation', 'document', 'report', 'website', 'image')`,
      ),
      check(
        "run_estimate_parameters_values_check",
        sql`${table.secondsPerUnit} > 0 AND ${table.creditsPerUnit} >= 0 AND ${table.trainingRuns} > 0 AND ${table.validationRuns} > 0`,
      ),
    ];
  },
);

/** Daily seven-day slide timings are independent of the credit holdout. */
export const presentationTimings = pgTable(
  "presentation_timings",
  {
    asOf: date("as_of").primaryKey(),
    samples: integer("samples").notNull(),
    p20: integer("p20").notNull(),
    p50: integer("p50").notNull(),
    p90: integer("p90").notNull(),
  },
  (table) => {
    return [
      check(
        "presentation_timings_order",
        sql`${table.samples} >= 0 AND ${table.p20} > 0 AND ${table.p20} <= ${table.p50} AND ${table.p50} <= ${table.p90}`,
      ),
    ];
  },
);
