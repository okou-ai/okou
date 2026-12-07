-- Drop agent_runs.workflow_automation_id and model_provider_account_identity
-- with their foreign key and index. #54478 and #54479 removed every reader, and
-- #54678 removed both columns from the runtime agent_runs projection and every
-- writer. The enforced API rollback floor pi-codex-writer-retired
-- (6d6f676cab, #54685) contains #54678, so no serving or rollback API names
-- them in any INSERT, SELECT or RETURNING projection.
-- DROP COLUMN would silently remove the three checks that reference these
-- columns. Drop them explicitly and restore them without those references. Each
-- replacement only removes a conjunct, so every existing row already satisfies
-- it. NOT VALID keeps this ACCESS EXCLUSIVE section catalog-only; the next
-- migration validates existing rows.
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_personal_capture_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_builtin_capture_owner_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_metadata_presence_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_workflow_automation_id_workflow_automations_id_fk";
--> statement-breakpoint
DROP INDEX "idx_agent_runs_workflow_automation";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "workflow_automation_id";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "model_provider_account_identity";--> statement-breakpoint
ALTER TABLE "agent_runs" ADD CONSTRAINT "agent_runs_personal_capture_check" CHECK ("agent_runs"."model_provider" NOT IN ('codex-oauth-token', 'claude-code-oauth-token') OR COALESCE((
          "agent_runs"."built_in_model_key_id" IS NULL AND "agent_runs"."model_usage_provider" IS NULL AND
          "agent_runs"."model_long_context_min_total_input_tokens" IS NULL AND
          (NOT ("agent_runs"."launch_snapshot" IS NOT NULL AND "agent_runs"."status" IN ('pending', 'running')) OR
            "agent_runs"."selected_model" IS NOT NULL) AND
          (
            ("agent_runs"."model_runtime_model" IS NULL AND NOT (
              "agent_runs"."launch_snapshot" IS NOT NULL AND "agent_runs"."status" IN ('pending', 'running')
            )) OR (
              "agent_runs"."model_runtime_model" IS NOT NULL AND
              ("agent_runs"."model_runtime_provider" = "agent_runs"."model_provider" OR (
                "agent_runs"."model_provider" = 'codex-oauth-token' AND
                "agent_runs"."model_runtime_provider" = 'openai-codex'
              )) AND
              ("agent_runs"."selected_model" IS NULL OR "agent_runs"."selected_model" <> 'auto') AND
              "agent_runs"."model_provider_id" IS NOT NULL
            )
          )
        ), false)) NOT VALID;--> statement-breakpoint
ALTER TABLE "agent_runs" ADD CONSTRAINT "agent_runs_builtin_capture_owner_check" CHECK ("agent_runs"."model_provider" <> 'built-in' OR COALESCE((
          ("agent_runs"."model_provider_id" IS NULL OR (
            "agent_runs"."status" IN ('completed', 'failed', 'cancelled', 'timeout') AND
            "agent_runs"."model_runtime_provider" IS NULL AND "agent_runs"."model_runtime_model" IS NULL AND
            "agent_runs"."built_in_model_key_id" IS NULL AND "agent_runs"."model_usage_provider" IS NULL AND
            "agent_runs"."model_long_context_min_total_input_tokens" IS NULL
          )) AND
          ("agent_runs"."model_runtime_model" IS NULL OR (
            "agent_runs"."built_in_model_key_id" IS NOT NULL AND
            "agent_runs"."model_runtime_provider" NOT IN ('codex-oauth-token', 'claude-code-oauth-token')
          )) AND (NOT (
            "agent_runs"."launch_snapshot" IS NOT NULL AND "agent_runs"."status" IN ('pending', 'running') AND
            "agent_runs"."selected_model" IS NOT DISTINCT FROM 'auto'
          ) OR "agent_runs"."model_usage_provider" IS NOT NULL)
        ), false)) NOT VALID;--> statement-breakpoint
ALTER TABLE "agent_runs" ADD CONSTRAINT "agent_runs_metadata_presence_check" CHECK ((
          (
            "agent_runs"."trigger_source" IS NULL AND
            "agent_runs"."autonomy_budget" IS NULL AND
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
