import { sql } from "drizzle-orm";
import {
  bigint,
  check,
  index,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import { billingRunAttributionColumns } from "../columns/billing-run-attribution";

/** Content-free reconciliation identity; deliberately independent of content FKs.
 * A run with no incurred or outstanding billing obligation is provisional, not
 * permanently retained evidence.
 */
export const billingRunAttribution = pgTable(
  "billing_run_attribution",
  {
    ...billingRunAttributionColumns(),
    // Unused application column retained for API versions that still name it.
    // Drop physically in a later release.
    capturedAt: timestamp("captured_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("idx_billing_run_attribution_owner").on(
        table.orgId,
        table.userId,
        table.runId,
      ),
      check(
        "billing_run_attribution_credit_policy_check",
        sql`${table.creditChargePolicy} IN ('standard', 'official_workflow_free', 'platform_proactive')`,
      ),
      check(
        "billing_run_attribution_source_check",
        sql`${table.source} IN ('chat', 'automation', 'proactive', 'slack', 'discord', 'wechat', 'teams', 'telegram', 'email', 'agentphone', 'github', 'agent', 'other')`,
      ),
      check(
        "billing_run_attribution_thread_context_check",
        sql`(
        (${table.threadContext} = 'thread' AND ${table.threadId} IS NOT NULL)
        OR (${table.threadContext} IN ('threadless', 'unknown') AND ${table.threadId} IS NULL)
      )`,
      ),
      check(
        "billing_run_attribution_lifecycle_check",
        sql`(
          (${table.runLifecycleContext} IN ('unknown', 'legacy_unavailable')
            AND ${table.runTerminalStatus} IS NULL AND ${table.runCompletedAt} IS NULL)
          OR (${table.runLifecycleContext} = 'captured' AND (
            (${table.runTerminalStatus} IS NULL AND ${table.runCompletedAt} IS NULL)
            OR (${table.runTerminalStatus} IS NOT NULL
              AND ${table.runTerminalStatus} IN ('completed', 'failed', 'cancelled', 'timeout'))
          ))
        )`,
      ),
    ];
  },
);

/** Temporary operator checkpoint, removed after its report is accepted. */
export const billingAttributionBackfill = pgTable(
  "billing_attribution_backfill",
  {
    id: uuid("id").primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id"),
    runFrom: uuid("run_from"),
    runThrough: uuid("run_through"),
    phase: text("phase").notNull().default("runs"),
    cursor: uuid("cursor"),
    scanned: bigint("scanned", { mode: "number" }).notNull().default(0),
    populated: bigint("populated", { mode: "number" }).notNull().default(0),
    missingSource: bigint("missing_source", { mode: "number" })
      .notNull()
      .default(0),
    conflicts: bigint("conflicts", { mode: "number" }).notNull().default(0),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      check(
        "billing_attribution_backfill_phase_check",
        sql`${table.phase} IN ('runs', 'jobs', 'raw', 'hourly', 'done')`,
      ),
    ];
  },
);
