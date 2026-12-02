-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '5min';
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_workflow_automations_org_event_enabled";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_workflow_automations_org_event_enabled" ON "workflow_automations" USING btree ("org_id","event_type","created_at") WHERE "workflow_automations"."enabled" = true AND "workflow_automations"."kind" = 'event';
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
