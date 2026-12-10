-- okou:non-transactional
-- Build new billing ledger and data-router indexes online without blocking writes.
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_data_router_requests_owner_created";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_data_router_requests_owner_created" ON "data_router_requests" USING btree ("org_id","user_id","created_at" DESC NULLS LAST);
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_usage_event_hourly_rollup_thread_id";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_usage_event_hourly_rollup_thread_id" ON "usage_event_hourly_rollup" USING btree ("thread_id") WHERE "usage_event_hourly_rollup"."thread_id" IS NOT NULL;
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_usage_event_thread_id";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_usage_event_thread_id" ON "usage_event" USING btree ("thread_id") WHERE "usage_event"."thread_id" IS NOT NULL;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
