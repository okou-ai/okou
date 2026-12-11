ALTER TABLE "agent_run_connector_diagnostic_registrations" DROP CONSTRAINT "agent_run_connector_diagnostic_registrations_run_id_agent_runs_id_fk";
--> statement-breakpoint
ALTER TABLE "built_in_generation_jobs" DROP CONSTRAINT "built_in_generation_jobs_run_id_agent_runs_id_fk";
--> statement-breakpoint
ALTER TABLE "chat_output_materializations" DROP CONSTRAINT "chat_output_materializations_run_id_agent_runs_id_fk";
