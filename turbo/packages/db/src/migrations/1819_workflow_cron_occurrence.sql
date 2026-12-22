ALTER TABLE "workflow_automations" ADD COLUMN "last_cron_input_id" uuid;--> statement-breakpoint
ALTER TABLE "workflow_automations" ADD COLUMN "last_credit_skip_at" timestamp;