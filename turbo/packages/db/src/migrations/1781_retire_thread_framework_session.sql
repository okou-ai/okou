-- Drop the retired chat thread framework session columns. No serving or
-- rollback-eligible API names them: #57102 is pinned as the enforced API
-- rollback floor (chat-thread-framework-session-retired-api).
-- Default RESTRICT semantics fail instead of silently dropping unexpected dependents.
ALTER TABLE "chat_threads" DROP COLUMN "framework";--> statement-breakpoint
ALTER TABLE "chat_threads" DROP COLUMN "framework_session_id";--> statement-breakpoint
ALTER TABLE "chat_threads" DROP COLUMN "framework_session_run_id";