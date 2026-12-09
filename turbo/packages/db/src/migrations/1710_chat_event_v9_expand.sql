-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
ALTER TABLE "chat_events" ADD COLUMN IF NOT EXISTS "user_id" text;
--> statement-breakpoint
ALTER TABLE "chat_events" ADD COLUMN IF NOT EXISTS "org_id" text;
--> statement-breakpoint
ALTER TABLE "chat_events" ADD COLUMN IF NOT EXISTS "autonomy_budget" integer;
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_events_autonomy_budget_check'
      AND conrelid = 'public.chat_events'::regclass
  ) THEN
    ALTER TABLE "chat_events"
      ADD CONSTRAINT "chat_events_autonomy_budget_check"
      CHECK ("chat_events"."autonomy_budget" IS NULL OR ("chat_events"."autonomy_budget" >= 0 AND "chat_events"."autonomy_budget" <= 128))
      NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_events"
  VALIDATE CONSTRAINT "chat_events_autonomy_budget_check";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "chat_events_manual_input_owner_created_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "chat_events_manual_input_owner_created_idx"
  ON "chat_events" USING btree ("org_id","user_id","created_at" DESC NULLS LAST)
  WHERE "chat_events"."event_type" IN ('input.prompt', 'input.budget') AND "chat_events"."context_type" IN ('web', 'slack', 'discord', 'wechat', 'feishu', 'teams', 'telegram', 'agentphone', 'email') AND "chat_events"."user_id" IS NOT NULL AND "chat_events"."org_id" IS NOT NULL;
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "chat_events_v9_owner_backfill_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "chat_events_v9_owner_backfill_idx"
  ON "chat_events" USING btree ("created_at" DESC NULLS LAST,"id" DESC NULLS LAST)
  WHERE "chat_events"."user_id" IS NULL OR "chat_events"."org_id" IS NULL;
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "chat_events_v9_followups_cleanup_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "chat_events_v9_followups_cleanup_idx"
  ON "chat_events" USING btree ("created_at" DESC NULLS LAST,"id" DESC NULLS LAST)
  WHERE "chat_events"."event_type" = 'output.followups';
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
