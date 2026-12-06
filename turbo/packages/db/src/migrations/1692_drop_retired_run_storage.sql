-- Drop run storage that no serving or rollback API version reads or writes.
-- #54391 removed these agent_runs and agent_run_callbacks columns from the
-- runtime projections and every writer, and removed the only
-- chat_agent_run_context writer. The latest API rollback floor
-- (optional-storage-mount-path-completion-reader, #54587) contains #54391, so
-- no supported API names them in any INSERT, SELECT or RETURNING projection.
-- RESTRICT fails instead of silently dropping an unexpected dependent object.
DROP TABLE "chat_agent_run_context" RESTRICT;--> statement-breakpoint
ALTER TABLE "agent_run_callbacks" DROP COLUMN "url";--> statement-breakpoint
ALTER TABLE "agent_run_callbacks" DROP COLUMN "encrypted_secret";--> statement-breakpoint
-- trigger_brief participates in agent_runs_metadata_presence_check, which
-- DROP COLUMN would silently remove. Drop the check explicitly and restore it
-- without trigger_brief. The replacement only removes a conjunct, so every
-- existing row already satisfies it. NOT VALID keeps this ACCESS EXCLUSIVE
-- section catalog-only; the next migration validates existing rows.
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_metadata_presence_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "sandbox_reuse_result";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "workspace_reuse_result";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "active_input_enabled";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "trigger_brief";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "runner_version";--> statement-breakpoint
ALTER TABLE "agent_runs" ADD CONSTRAINT "agent_runs_metadata_presence_check" CHECK ((
          (
            "agent_runs"."trigger_source" IS NULL AND
            "agent_runs"."autonomy_budget" IS NULL AND
            "agent_runs"."workflow_automation_id" IS NULL AND
            "agent_runs"."model_provider" IS NULL AND
            "agent_runs"."model_provider_id" IS NULL AND
            "agent_runs"."model_provider_credential_scope" IS NULL AND
            "agent_runs"."selected_model" IS NULL AND
            "agent_runs"."model_runtime_provider" IS NULL AND
            "agent_runs"."model_runtime_model" IS NULL AND
            "agent_runs"."built_in_model_key_id" IS NULL AND
            "agent_runs"."codex_service_tier" IS NULL AND
            "agent_runs"."selected_image_model" IS NULL AND
            "agent_runs"."chat_thread_id" IS NULL AND
            "agent_runs"."api_started_at" IS NULL AND
            "agent_runs"."first_assistant_event_acknowledged_at" IS NULL AND
            "agent_runs"."summary" IS NULL
          ) OR (
            "agent_runs"."trigger_source" IS NOT NULL AND
            "agent_runs"."autonomy_budget" IS NOT NULL
          )
        )) NOT VALID;
