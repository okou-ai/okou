-- Drop run storage that no serving or rollback API version reads or writes.
-- archived_task_runs lost its last reader and writer with the task archive
-- feature, run_output_legacy_pi_events was the citation buffer for retired Pi
-- guests, and sandbox telemetry moved to Axiom. RESTRICT fails instead of
-- silently dropping an unexpected dependent object.
DROP TABLE "archived_task_runs" RESTRICT;--> statement-breakpoint
DROP TABLE "run_output_legacy_pi_events" RESTRICT;--> statement-breakpoint
DROP TABLE "sandbox_telemetry" RESTRICT;--> statement-breakpoint
-- These agent_runs columns have been migration-only since #40887 or earlier,
-- so neither current main nor the latest API rollback floor names them in any
-- INSERT, SELECT or RETURNING projection.
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_official_workflow_provenance_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "official_workflow_provenance";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "artifact_result";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "error";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "append_system_prompt";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "vars";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "secret_names";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "credit_admitted";
