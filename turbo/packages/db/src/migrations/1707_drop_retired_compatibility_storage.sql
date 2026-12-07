-- Drop retired storage that no serving or rollback-eligible API reads or writes.
-- #54817 removed all runtime and SQL-function dependencies on
-- org_plan_entitlements.member_invitation_lifetime_limit and
-- users.free_member_invitation_attempts; #54752 and #54862 removed all readers
-- and writers of run_built_in_admissions, start_run_built_in_admission, and the
-- four write-only agent_runs columns (summary,
-- model_long_context_min_total_input_tokens, reasoning_effort,
-- codex_service_tier). Both preparation commits are pinned as enforced API
-- rollback floors (invitation-attempt-storage-independent-api and
-- run-built-in-admissions-independent-api).
-- RESTRICT fails instead of silently dropping an unexpected dependent object.
DROP FUNCTION "public"."start_run_built_in_admission"(uuid, timestamp without time zone, integer, integer, integer) RESTRICT;--> statement-breakpoint
DROP TABLE "run_built_in_admissions" RESTRICT;--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_personal_capture_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_builtin_capture_owner_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_usage_capture_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_metadata_presence_check";--> statement-breakpoint
ALTER TABLE "org_plan_entitlements" DROP CONSTRAINT "chk_org_plan_entitlements_member_invitation_lifetime";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "summary";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "model_long_context_min_total_input_tokens";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "reasoning_effort";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP COLUMN "codex_service_tier";--> statement-breakpoint
ALTER TABLE "org_plan_entitlements" DROP COLUMN "member_invitation_lifetime_limit";--> statement-breakpoint
ALTER TABLE "users" DROP COLUMN "free_member_invitation_attempts";--> statement-breakpoint
ALTER TABLE "agent_runs" ADD CONSTRAINT "agent_runs_personal_capture_check" CHECK ("agent_runs"."model_provider" NOT IN ('codex-oauth-token', 'claude-code-oauth-token', 'antigravity') OR COALESCE((
          "agent_runs"."built_in_model_key_id" IS NULL AND "agent_runs"."model_usage_provider" IS NULL AND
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
            "agent_runs"."built_in_model_key_id" IS NULL AND "agent_runs"."model_usage_provider" IS NULL
          )) AND
          ("agent_runs"."model_runtime_model" IS NULL OR (
            "agent_runs"."built_in_model_key_id" IS NOT NULL AND
            "agent_runs"."model_runtime_provider" NOT IN ('codex-oauth-token', 'claude-code-oauth-token', 'antigravity')
          )) AND (NOT (
            "agent_runs"."launch_snapshot" IS NOT NULL AND "agent_runs"."status" IN ('pending', 'running') AND
            "agent_runs"."selected_model" IS NOT DISTINCT FROM 'auto'
          ) OR "agent_runs"."model_usage_provider" IS NOT NULL)
        ), false)) NOT VALID;--> statement-breakpoint
ALTER TABLE "agent_runs" ADD CONSTRAINT "agent_runs_usage_capture_check" CHECK ("agent_runs"."model_usage_provider" IS NULL OR COALESCE((
          char_length("agent_runs"."model_usage_provider") > 0 AND "agent_runs"."model_provider" = 'built-in' AND
          "agent_runs"."model_runtime_provider" IS NOT NULL AND "agent_runs"."model_runtime_model" IS NOT NULL AND
          "agent_runs"."built_in_model_key_id" IS NOT NULL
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
            "agent_runs"."selected_image_model" IS NULL AND
            "agent_runs"."chat_thread_id" IS NULL AND
            "agent_runs"."api_started_at" IS NULL AND
            "agent_runs"."first_assistant_event_acknowledged_at" IS NULL
          ) OR (
            "agent_runs"."trigger_source" IS NOT NULL AND
            "agent_runs"."autonomy_budget" IS NOT NULL
          )
        )) NOT VALID;