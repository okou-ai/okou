-- Drop seven retired active_agent_runs columns: debug_run, framework,
-- framework_session_id, prompt, last_event_sequence, latest_result_sequence and
-- latest_result_text. #55743 (378ccd5344) removed every API read and write:
-- the debug flag reaches the sandbox through launch facts, the Thread binding
-- owns native session identity, callbacks and activity summaries read the
-- request from the Run's input.prompt chat event, completion uses the
-- Runner-reported last event sequence, and the completion result fallback is
-- gone. chat_threads.framework and framework_session_id are unchanged.
-- The active-run-retired-columns-dropped-api rollback floor excludes every API
-- before #55743, which still writes debug_run and prompt on launch, the session
-- identity on capture, and the latest result on output, and reads them during
-- completion. No constraint, index, trigger, view or function references these
-- columns. Each DROP COLUMN is catalog-only; the first takes ACCESS EXCLUSIVE
-- on active_agent_runs under the default 1s lock_timeout until commit.
ALTER TABLE "active_agent_runs" DROP COLUMN "debug_run";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "framework";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "framework_session_id";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "prompt";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "last_event_sequence";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "latest_result_sequence";--> statement-breakpoint
ALTER TABLE "active_agent_runs" DROP COLUMN "latest_result_text";