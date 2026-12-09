-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
ALTER TABLE "chat_threads" ADD COLUMN IF NOT EXISTS "workspace_connection_id" uuid;
--> statement-breakpoint
ALTER TABLE "chat_threads" ADD COLUMN IF NOT EXISTS "workspace_path" text;
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_threads_workspace_connection_id_computer_use_hosts_id_fk'
      AND conrelid = 'public.chat_threads'::regclass
  ) THEN
    ALTER TABLE "chat_threads"
      ADD CONSTRAINT "chat_threads_workspace_connection_id_computer_use_hosts_id_fk"
      FOREIGN KEY ("workspace_connection_id")
      REFERENCES "public"."computer_use_hosts"("id")
      ON DELETE set null ON UPDATE no action NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_threads"
  VALIDATE CONSTRAINT "chat_threads_workspace_connection_id_computer_use_hosts_id_fk";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "chat_threads_user_workspace_idx";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "chat_threads_user_workspace_idx"
  ON "chat_threads" USING btree ("user_id","org_id","updated_at" DESC NULLS LAST)
  WHERE "chat_threads"."workspace_connection_id" IS NOT NULL AND "chat_threads"."workspace_path" IS NOT NULL;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
