-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
ALTER TABLE "active_agent_runs" ADD COLUMN IF NOT EXISTS "activity" jsonb;
--> statement-breakpoint
ALTER TABLE "last_thread_run_meta" ADD COLUMN IF NOT EXISTS "user_id" text;
--> statement-breakpoint
ALTER TABLE "last_thread_run_meta" ADD COLUMN IF NOT EXISTS "org_id" text;
--> statement-breakpoint
ALTER TABLE "last_thread_run_meta" ADD COLUMN IF NOT EXISTS "activity" jsonb;
--> statement-breakpoint
-- A failed concurrent build can leave an invalid index behind.
DROP INDEX CONCURRENTLY IF EXISTS "last_thread_run_meta_user_org_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "last_thread_run_meta_user_org_idx" ON "last_thread_run_meta" USING btree ("user_id","org_id");
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
