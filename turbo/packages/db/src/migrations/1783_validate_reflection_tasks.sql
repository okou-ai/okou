-- Validate the expanded task sets without blocking concurrent dispatch.
SET LOCAL statement_timeout = '120s';
--> statement-breakpoint
ALTER TABLE "proactive_occurrences" VALIDATE CONSTRAINT "chk_proactive_occurrence_task";
--> statement-breakpoint
ALTER TABLE "proactive_schedules" VALIDATE CONSTRAINT "chk_proactive_schedule_task";
