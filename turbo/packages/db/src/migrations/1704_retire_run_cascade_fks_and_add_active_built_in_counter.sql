ALTER TABLE "chat_response_feedback" DROP CONSTRAINT "chat_response_feedback_run_id_agent_runs_id_fk";
--> statement-breakpoint
ALTER TABLE "data_router_requests" DROP CONSTRAINT "data_router_requests_run_id_agent_runs_id_fk";
--> statement-breakpoint
ALTER TABLE "active_agent_runs" ADD COLUMN "built_in_started_count" integer DEFAULT 0 NOT NULL;