-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
CREATE TABLE IF NOT EXISTS "workspaces" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"connection_id" uuid NOT NULL,
	"path" text NOT NULL,
	"name" text NOT NULL,
	"skills" jsonb DEFAULT '[]'::jsonb NOT NULL,
	"skills_hash" text,
	"skills_revision" integer DEFAULT 0 NOT NULL,
	"skills_synced_at" timestamp,
	"last_used_at" timestamp DEFAULT now() NOT NULL,
	"archived_at" timestamp,
	"created_at" timestamp DEFAULT now() NOT NULL,
	"updated_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "workspaces_path_non_empty_check" CHECK (char_length("workspaces"."path") > 0),
	CONSTRAINT "workspaces_name_non_empty_check" CHECK (char_length("workspaces"."name") > 0)
);
--> statement-breakpoint
ALTER TABLE "chat_threads" ADD COLUMN IF NOT EXISTS "workspace_id" uuid;
--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "local_port" integer;
--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "local_token" text;
--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "personal_skills" jsonb DEFAULT '[]'::jsonb NOT NULL;
--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "personal_skills_hash" text;
--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "personal_skills_revision" integer DEFAULT 0 NOT NULL;
--> statement-breakpoint
ALTER TABLE "computer_use_hosts" ADD COLUMN IF NOT EXISTS "personal_skills_synced_at" timestamp;
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'workspaces_connection_id_computer_use_hosts_id_fk'
      AND conrelid = 'public.workspaces'::regclass
  ) THEN
    ALTER TABLE "workspaces"
      ADD CONSTRAINT "workspaces_connection_id_computer_use_hosts_id_fk"
      FOREIGN KEY ("connection_id")
      REFERENCES "public"."computer_use_hosts"("id")
      ON DELETE cascade ON UPDATE no action NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "workspaces"
  VALIDATE CONSTRAINT "workspaces_connection_id_computer_use_hosts_id_fk";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "uq_workspaces_org_user_connection_path";
--> statement-breakpoint
CREATE UNIQUE INDEX CONCURRENTLY "uq_workspaces_org_user_connection_path"
  ON "workspaces" USING btree ("org_id","user_id","connection_id","path");
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_workspaces_user_active_last_used";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_workspaces_user_active_last_used"
  ON "workspaces" USING btree ("org_id","user_id","last_used_at" DESC NULLS LAST,"id" DESC NULLS LAST)
  WHERE "workspaces"."archived_at" IS NULL;
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_workspaces_connection_active";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_workspaces_connection_active"
  ON "workspaces" USING btree ("connection_id")
  WHERE "workspaces"."archived_at" IS NULL;
--> statement-breakpoint
INSERT INTO "workspaces" (
  "org_id",
  "user_id",
  "connection_id",
  "path",
  "name",
  "last_used_at",
  "created_at",
  "updated_at"
)
SELECT DISTINCT ON (
  ct."org_id",
  ct."user_id",
  (ct."workspace" ->> 'connectionId')::uuid,
  ct."workspace" ->> 'path'
)
  ct."org_id",
  ct."user_id",
  (ct."workspace" ->> 'connectionId')::uuid,
  ct."workspace" ->> 'path',
  COALESCE(
    NULLIF(
      regexp_replace(
        regexp_replace(ct."workspace" ->> 'path', '/+$', ''),
        '^.*/',
        ''
      ),
      ''
    ),
    ct."workspace" ->> 'path'
  ),
  ct."updated_at",
  ct."created_at",
  ct."updated_at"
FROM "chat_threads" ct
INNER JOIN "computer_use_hosts" h
  ON h."id" = (ct."workspace" ->> 'connectionId')::uuid
  AND h."org_id" = ct."org_id"
  AND h."user_id" = ct."user_id"
WHERE ct."workspace" IS NOT NULL
  AND (ct."workspace" ->> 'connectionId') ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
ORDER BY
  ct."org_id",
  ct."user_id",
  (ct."workspace" ->> 'connectionId')::uuid,
  ct."workspace" ->> 'path',
  ct."updated_at" DESC
ON CONFLICT ("org_id", "user_id", "connection_id", "path") DO NOTHING;
--> statement-breakpoint
UPDATE "chat_threads" ct
SET "workspace_id" = w."id"
FROM "workspaces" w
WHERE ct."workspace_id" IS NULL
  AND ct."workspace" IS NOT NULL
  AND (ct."workspace" ->> 'connectionId') ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
  AND w."org_id" = ct."org_id"
  AND w."user_id" = ct."user_id"
  AND w."connection_id" = (ct."workspace" ->> 'connectionId')::uuid
  AND w."path" = ct."workspace" ->> 'path';
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'chat_threads_workspace_id_workspaces_id_fk'
      AND conrelid = 'public.chat_threads'::regclass
  ) THEN
    ALTER TABLE "chat_threads"
      ADD CONSTRAINT "chat_threads_workspace_id_workspaces_id_fk"
      FOREIGN KEY ("workspace_id")
      REFERENCES "public"."workspaces"("id")
      ON DELETE set null ON UPDATE no action NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "chat_threads"
  VALIDATE CONSTRAINT "chat_threads_workspace_id_workspaces_id_fk";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_chat_threads_workspace_id";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_chat_threads_workspace_id"
  ON "chat_threads" USING btree ("workspace_id")
  WHERE "chat_threads"."workspace_id" IS NOT NULL;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
