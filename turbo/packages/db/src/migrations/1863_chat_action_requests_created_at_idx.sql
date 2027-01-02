-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '5min';
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "chat_action_requests_created_at_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "chat_action_requests_created_at_idx" ON "chat_action_requests" USING btree ("created_at");
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
