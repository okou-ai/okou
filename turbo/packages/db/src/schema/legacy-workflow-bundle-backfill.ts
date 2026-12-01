import { sql } from "drizzle-orm";
import {
  check,
  index,
  integer,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

export type LegacyWorkflowBundleBackfillStatus =
  | "pending"
  | "running"
  | "retryable"
  | "failed"
  | "migrated"
  | "canonical"
  | "deleted";

/** Temporary work and reconciliation state for #52042. Survives Workflow deletion. */
export const legacyWorkflowBundleBackfill = pgTable(
  "legacy_workflow_bundle_backfill",
  {
    workflowId: uuid("workflow_id").primaryKey(),
    status: text("status")
      .$type<LegacyWorkflowBundleBackfillStatus>()
      .notNull()
      .default("pending"),
    availableAt: timestamp("available_at").notNull().defaultNow(),
    leaseId: uuid("lease_id"),
    leaseExpiresAt: timestamp("lease_expires_at"),
    failureCount: integer("failure_count").notNull().default(0),
    verifiedTargetHash: text("verified_target_hash"),
    updatedAt: timestamp("updated_at").notNull().defaultNow(),
  },
  (work) => {
    return [
      index("idx_legacy_workflow_bundle_backfill_claim")
        .on(work.availableAt, work.workflowId)
        .where(sql`${work.status} IN ('pending', 'retryable', 'running')`),
      check(
        "legacy_workflow_bundle_backfill_status_check",
        sql`${work.status} IN ('pending', 'running', 'retryable', 'failed', 'migrated', 'canonical', 'deleted')`,
      ),
      check(
        "legacy_workflow_bundle_backfill_lease_check",
        sql`(${work.status} = 'running' AND ${work.leaseId} IS NOT NULL AND ${work.leaseExpiresAt} IS NOT NULL)
        OR (${work.status} <> 'running' AND ${work.leaseId} IS NULL AND ${work.leaseExpiresAt} IS NULL)`,
      ),
      check(
        "legacy_workflow_bundle_backfill_hash_check",
        sql`(${work.status} IN ('migrated', 'canonical') AND ${work.verifiedTargetHash} IS NOT NULL AND ${work.verifiedTargetHash} ~ '^[a-f0-9]{64}$')
        OR (${work.status} NOT IN ('migrated', 'canonical') AND ${work.verifiedTargetHash} IS NULL)`,
      ),
      check(
        "legacy_workflow_bundle_backfill_failures_check",
        sql`${work.failureCount} >= 0`,
      ),
    ];
  },
);
