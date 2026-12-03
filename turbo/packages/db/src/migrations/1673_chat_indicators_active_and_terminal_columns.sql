-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
ALTER TABLE "active_agent_runs" ADD COLUMN IF NOT EXISTS "created_at" timestamp DEFAULT now() NOT NULL;
--> statement-breakpoint
ALTER TABLE "chat_threads" ADD COLUMN IF NOT EXISTS "last_terminal_at" timestamp;
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_chat_threads_user_org_last_terminal_id";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_chat_threads_user_org_last_terminal_id" ON "chat_threads" USING btree ("user_id","org_id","last_terminal_at" DESC NULLS LAST,"id" DESC NULLS LAST) WHERE "chat_threads"."hidden" = false AND "chat_threads"."muted" = false AND "chat_threads"."last_terminal_at" IS NOT NULL;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
