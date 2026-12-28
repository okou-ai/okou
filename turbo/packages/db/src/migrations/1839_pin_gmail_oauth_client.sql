ALTER TABLE "connector_oauth_states" ADD COLUMN "oauth_client_id" text;--> statement-breakpoint
ALTER TABLE "connectors" ADD COLUMN "oauth_client_id" text;