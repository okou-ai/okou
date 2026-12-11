-- Drop retired billing_run_attribution, billing_attribution_backfill, and
-- legacy billing attribution/run_id columns, indexes, and checks on
-- usage_event and usage_event_hourly_rollup. #55487 stopped every production
-- read and write of these objects and is pinned as an enforced API rollback
-- floor (billing-ledger-agent-runs-independent-api).
-- RESTRICT / default RESTRICT semantics fail instead of silently dropping
-- unexpected dependents.
DROP TABLE "billing_run_attribution" RESTRICT;--> statement-breakpoint
DROP TABLE IF EXISTS "billing_attribution_backfill" RESTRICT;--> statement-breakpoint
ALTER TABLE "usage_event_hourly_rollup" DROP CONSTRAINT "usage_event_hourly_rollup_billing_context_check";--> statement-breakpoint
ALTER TABLE "usage_event" DROP CONSTRAINT "usage_event_billing_context_check";--> statement-breakpoint
DROP INDEX "idx_usage_event_hourly_rollup_billing_run";--> statement-breakpoint
DROP INDEX "idx_usage_event_hourly_rollup_physical_grain";--> statement-breakpoint
DROP INDEX "idx_usage_event_hourly_rollup_run_id";--> statement-breakpoint
DROP INDEX "idx_usage_event_billing_run";--> statement-breakpoint
ALTER TABLE "usage_event_hourly_rollup" DROP COLUMN "run_id";--> statement-breakpoint
ALTER TABLE "usage_event_hourly_rollup" DROP COLUMN "billing_run_id";--> statement-breakpoint
ALTER TABLE "usage_event_hourly_rollup" DROP COLUMN "billing_anchor_at";--> statement-breakpoint
ALTER TABLE "usage_event_hourly_rollup" DROP COLUMN "billing_context";--> statement-breakpoint
ALTER TABLE "usage_event" DROP COLUMN "billing_run_id";--> statement-breakpoint
ALTER TABLE "usage_event" DROP COLUMN "billing_anchor_at";--> statement-breakpoint
ALTER TABLE "usage_event" DROP COLUMN "billing_context";
