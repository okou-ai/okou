ALTER TABLE "usage_event_hourly_rollup" DROP CONSTRAINT "usage_event_hourly_rollup_run_id_agent_runs_id_fk";
--> statement-breakpoint
ALTER TABLE "usage_event" DROP CONSTRAINT "usage_event_run_id_agent_runs_id_fk";
--> statement-breakpoint
ALTER TABLE "data_router_requests" ADD COLUMN "org_id" text;--> statement-breakpoint
ALTER TABLE "data_router_requests" ADD COLUMN "user_id" text;--> statement-breakpoint
ALTER TABLE "usage_event_hourly_rollup" ADD COLUMN "thread_id" uuid;--> statement-breakpoint
ALTER TABLE "usage_event" ADD COLUMN "thread_id" uuid;--> statement-breakpoint
-- Price platform proactive model runs at 0 credits directly in usage_pricing
-- instead of relying on per-run credit_charge_policy overrides.
INSERT INTO "usage_pricing" ("kind", "provider", "category", "unit_price", "unit_size")
SELECT 'model', '@preset/okou-proactive', category, 0, 1000000
FROM unnest(ARRAY[
  'tokens.input',
  'tokens.output',
  'tokens.cache_read',
  'tokens.cache_creation',
  'tokens.input.long_context',
  'tokens.output.long_context',
  'tokens.cache_read.long_context',
  'tokens.cache_creation.long_context',
  '__fallback__'
]) AS categories(category)
ON CONFLICT ("kind", "provider", "category") DO NOTHING;
