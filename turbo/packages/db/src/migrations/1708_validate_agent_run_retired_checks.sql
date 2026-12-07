-- The preceding migration commits the NOT VALID replacements and releases its
-- ACCESS EXCLUSIVE lock before these scans. VALIDATE holds only SHARE UPDATE
-- EXCLUSIVE, so Run reads and writes continue during each bounded full scan.
SET LOCAL statement_timeout = '120s';--> statement-breakpoint
ALTER TABLE "agent_runs" VALIDATE CONSTRAINT "agent_runs_personal_capture_check";--> statement-breakpoint
ALTER TABLE "agent_runs" VALIDATE CONSTRAINT "agent_runs_builtin_capture_owner_check";--> statement-breakpoint
ALTER TABLE "agent_runs" VALIDATE CONSTRAINT "agent_runs_usage_capture_check";--> statement-breakpoint
ALTER TABLE "agent_runs" VALIDATE CONSTRAINT "agent_runs_metadata_presence_check";
