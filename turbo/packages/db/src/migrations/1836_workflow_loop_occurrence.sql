ALTER TABLE "workflow_automations" ADD COLUMN "last_loop_started_at" timestamp;--> statement-breakpoint
ALTER TABLE "workflow_automations" ADD COLUMN "last_loop_input_id" uuid;