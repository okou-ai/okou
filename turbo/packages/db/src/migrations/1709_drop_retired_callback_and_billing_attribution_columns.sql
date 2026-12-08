-- Drop retired write-only columns that no serving or rollback-eligible API reads or writes.
-- #54862 removed all runtime reads and writes of agent_run_callbacks
-- (last_attempt_at, last_error, delivered_at, created_at) and
-- billing_run_attribution.captured_at. That preparation commit
-- (ffb999dd0663a2249778b8e76bf6658b197ee6cf) is already deployed to production
-- and pinned by the enforced API rollback floor
-- run-built-in-admissions-independent-api.
ALTER TABLE "agent_run_callbacks" DROP COLUMN "last_attempt_at";--> statement-breakpoint
ALTER TABLE "agent_run_callbacks" DROP COLUMN "last_error";--> statement-breakpoint
ALTER TABLE "agent_run_callbacks" DROP COLUMN "delivered_at";--> statement-breakpoint
ALTER TABLE "agent_run_callbacks" DROP COLUMN "created_at";--> statement-breakpoint
ALTER TABLE "billing_run_attribution" DROP COLUMN "captured_at";
