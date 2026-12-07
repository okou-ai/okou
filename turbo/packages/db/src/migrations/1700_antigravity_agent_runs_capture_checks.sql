-- Add 'antigravity' to both capture checks with NOT VALID so the
-- ACCESS EXCLUSIVE drop+add step remains catalog-only under the 1s lock timeout;
-- the next migration validates existing rows under SHARE UPDATE EXCLUSIVE.
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_personal_capture_check";--> statement-breakpoint
ALTER TABLE "agent_runs" DROP CONSTRAINT "agent_runs_builtin_capture_owner_check";--> statement-breakpoint
ALTER TABLE "agent_runs" ADD CONSTRAINT "agent_runs_personal_capture_check" CHECK ("agent_runs"."model_provider" NOT IN ('codex-oauth-token', 'claude-code-oauth-token', 'antigravity') OR COALESCE((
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
            "agent_runs"."model_runtime_provider" NOT IN ('codex-oauth-token', 'claude-code-oauth-token', 'antigravity')
          )) AND (NOT (
            "agent_runs"."launch_snapshot" IS NOT NULL AND "agent_runs"."status" IN ('pending', 'running') AND
            "agent_runs"."selected_model" IS NOT DISTINCT FROM 'auto'
          ) OR "agent_runs"."model_usage_provider" IS NOT NULL)
        ), false)) NOT VALID;
