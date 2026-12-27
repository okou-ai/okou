ALTER TABLE "connector_oauth_states" ADD COLUMN "completion_binding" jsonb;--> statement-breakpoint
ALTER TABLE "connector_oauth_states" ADD COLUMN "pending_returns" jsonb;