-- The preceding expand migration commits the NOT VALID replacements and
-- releases its ACCESS EXCLUSIVE lock before this scan. VALIDATE holds only
-- SHARE UPDATE EXCLUSIVE, so Run reads and writes continue concurrently.
SET LOCAL statement_timeout = '120s';
--> statement-breakpoint
ALTER TABLE "agent_runs"
  VALIDATE CONSTRAINT "agent_runs_personal_capture_check",
  VALIDATE CONSTRAINT "agent_runs_builtin_capture_owner_check";
