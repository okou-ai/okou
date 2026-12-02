ALTER TABLE "active_agent_runs" DROP CONSTRAINT "active_agent_runs_activity_entries_bound";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "activity_entries";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "activity_revision";--> statement-breakpoint
ALTER TABLE "chat_output_materializations" DROP COLUMN "latest_output_sequence";--> statement-breakpoint
ALTER TABLE "chat_output_materializations" DROP COLUMN "latest_output_text";