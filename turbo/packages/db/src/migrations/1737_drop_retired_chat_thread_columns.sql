-- Drop retired chat_thread_events and chat_threads columns that no serving or
-- rollback-eligible API reads or writes. #55354 removed every remaining SQL
-- writer of chat_thread_events.{computer_use_host_id, cloud_browser_enabled},
-- updated public.delete_chat_thread_content, and removed
-- chat_threads.{cloud_browser_enabled, workspace_connection_id, workspace_path}
-- from runtime/chat-thread.ts; #55354 is pinned as an enforced API rollback
-- floor (chat-thread-legacy-columns-independent-api).
-- Default RESTRICT semantics fail instead of silently dropping unexpected dependents.
ALTER TABLE "chat_thread_events" DROP CONSTRAINT "chat_thread_events_computer_access_check";--> statement-breakpoint
ALTER TABLE "chat_threads" DROP CONSTRAINT "chat_threads_computer_access_check";--> statement-breakpoint
ALTER TABLE "chat_threads" DROP CONSTRAINT "chat_threads_workspace_connection_id_computer_use_hosts_id_fk";
--> statement-breakpoint
DROP INDEX "chat_threads_user_workspace_idx";--> statement-breakpoint
ALTER TABLE "chat_thread_events" DROP COLUMN "computer_use_host_id";--> statement-breakpoint
ALTER TABLE "chat_thread_events" DROP COLUMN "cloud_browser_enabled";--> statement-breakpoint
ALTER TABLE "chat_threads" DROP COLUMN "cloud_browser_enabled";--> statement-breakpoint
ALTER TABLE "chat_threads" DROP COLUMN "workspace_connection_id";--> statement-breakpoint
ALTER TABLE "chat_threads" DROP COLUMN "workspace_path";
