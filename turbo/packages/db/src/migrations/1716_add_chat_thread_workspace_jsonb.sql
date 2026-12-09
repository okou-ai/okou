-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
ALTER TYPE "public"."chat_thread_event_kind" ADD VALUE IF NOT EXISTS 'workspace_updated';
--> statement-breakpoint
ALTER TABLE "chat_thread_events" ADD COLUMN IF NOT EXISTS "workspace" jsonb;
--> statement-breakpoint
ALTER TABLE "chat_threads" ADD COLUMN IF NOT EXISTS "workspace" jsonb;
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_thread_events_workspace_check'
      AND conrelid = 'public.chat_thread_events'::regclass
  ) THEN
    ALTER TABLE "chat_thread_events"
      ADD CONSTRAINT "chat_thread_events_workspace_check"
      CHECK (
        "chat_thread_events"."workspace" IS NULL OR (
          jsonb_typeof("chat_thread_events"."workspace") = 'object'
          AND jsonb_typeof("chat_thread_events"."workspace" -> 'connectionId') = 'string'
          AND jsonb_typeof("chat_thread_events"."workspace" -> 'path') = 'string'
          AND char_length("chat_thread_events"."workspace" ->> 'path') > 0
        )
      ) NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_thread_events"
  VALIDATE CONSTRAINT "chat_thread_events_workspace_check";
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_threads_workspace_check'
      AND conrelid = 'public.chat_threads'::regclass
  ) THEN
    ALTER TABLE "chat_threads"
      ADD CONSTRAINT "chat_threads_workspace_check"
      CHECK (
        "chat_threads"."workspace" IS NULL OR (
          jsonb_typeof("chat_threads"."workspace") = 'object'
          AND jsonb_typeof("chat_threads"."workspace" -> 'connectionId') = 'string'
          AND jsonb_typeof("chat_threads"."workspace" -> 'path') = 'string'
          AND char_length("chat_threads"."workspace" ->> 'path') > 0
        )
      ) NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_threads"
  VALIDATE CONSTRAINT "chat_threads_workspace_check";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "chat_threads_user_workspace_jsonb_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "chat_threads_user_workspace_jsonb_idx"
  ON "chat_threads" USING btree ("user_id","org_id","updated_at" DESC NULLS LAST)
  WHERE "chat_threads"."workspace" IS NOT NULL;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
