-- The preceding migration commits the NOT VALID replacement and releases its
-- ACCESS EXCLUSIVE lock before this scan. VALIDATE holds only SHARE UPDATE
-- EXCLUSIVE, so Run reads and writes continue during the bounded full scan.
SET LOCAL statement_timeout = '120s';--> statement-breakpoint
ALTER TABLE "agent_runs" VALIDATE CONSTRAINT "agent_runs_metadata_presence_check";
