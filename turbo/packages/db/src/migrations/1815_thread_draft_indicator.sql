ALTER TABLE "chat_thread_events" ADD COLUMN "has_draft" boolean;--> statement-breakpoint
ALTER TABLE "chat_threads" ADD COLUMN "has_draft" boolean DEFAULT false NOT NULL;
-- The migration runner backfills owner draft indicators with chatThreadMutation
-- in this same transaction before recording the journal entry.
