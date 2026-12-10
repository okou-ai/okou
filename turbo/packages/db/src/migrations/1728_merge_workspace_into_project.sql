-- okou:non-transactional
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10min';
--> statement-breakpoint
ALTER TABLE "project_events" ADD COLUMN IF NOT EXISTS "connection_id" uuid;
--> statement-breakpoint
ALTER TABLE "project_events" ADD COLUMN IF NOT EXISTS "path" text;
--> statement-breakpoint
ALTER TABLE "projects" ADD COLUMN IF NOT EXISTS "connection_id" uuid;
--> statement-breakpoint
ALTER TABLE "projects" ADD COLUMN IF NOT EXISTS "path" text;
--> statement-breakpoint
ALTER TABLE "projects" ADD COLUMN IF NOT EXISTS "skills" jsonb DEFAULT '[]'::jsonb NOT NULL;
--> statement-breakpoint
ALTER TABLE "projects" ADD COLUMN IF NOT EXISTS "skills_hash" text;
--> statement-breakpoint
ALTER TABLE "projects" ADD COLUMN IF NOT EXISTS "skills_revision" integer DEFAULT 0 NOT NULL;
--> statement-breakpoint
ALTER TABLE "projects" ADD COLUMN IF NOT EXISTS "skills_synced_at" timestamp;
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'projects_connection_id_computer_use_hosts_id_fk'
      AND conrelid = 'public.projects'::regclass
  ) THEN
    ALTER TABLE "projects"
      ADD CONSTRAINT "projects_connection_id_computer_use_hosts_id_fk"
      FOREIGN KEY ("connection_id")
      REFERENCES "public"."computer_use_hosts"("id")
      ON DELETE no action ON UPDATE no action NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "projects"
  VALIDATE CONSTRAINT "projects_connection_id_computer_use_hosts_id_fk";
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'projects_local_folder_pair_check'
      AND conrelid = 'public.projects'::regclass
  ) THEN
    ALTER TABLE "projects"
      ADD CONSTRAINT "projects_local_folder_pair_check"
      CHECK (("projects"."connection_id" IS NULL AND "projects"."path" IS NULL) OR ("projects"."connection_id" IS NOT NULL AND "projects"."path" IS NOT NULL AND char_length("projects"."path") > 0))
      NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "projects"
  VALIDATE CONSTRAINT "projects_local_folder_pair_check";
--> statement-breakpoint
DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_constraint
    WHERE conname = 'project_events_local_folder_pair_check'
      AND conrelid = 'public.project_events'::regclass
  ) THEN
    ALTER TABLE "project_events"
      ADD CONSTRAINT "project_events_local_folder_pair_check"
      CHECK (("project_events"."connection_id" IS NULL AND "project_events"."path" IS NULL) OR ("project_events"."connection_id" IS NOT NULL AND "project_events"."path" IS NOT NULL AND char_length("project_events"."path") > 0))
      NOT VALID;
  END IF;
END $$;
--> statement-breakpoint
ALTER TABLE "project_events"
  VALIDATE CONSTRAINT "project_events_local_folder_pair_check";
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "uq_projects_org_user_connection_path";
--> statement-breakpoint
CREATE UNIQUE INDEX CONCURRENTLY "uq_projects_org_user_connection_path"
  ON "projects" USING btree ("org_id","user_id","connection_id","path")
  WHERE "projects"."connection_id" IS NOT NULL;
--> statement-breakpoint
DROP INDEX CONCURRENTLY IF EXISTS "idx_projects_connection_active";
--> statement-breakpoint
CREATE INDEX CONCURRENTLY "idx_projects_connection_active"
  ON "projects" USING btree ("connection_id")
  WHERE "projects"."connection_id" IS NOT NULL AND "projects"."archived" = false;
--> statement-breakpoint
INSERT INTO "projects" (
  "id",
  "user_id",
  "org_id",
  "name",
  "archived",
  "last_archived_at",
  "connection_id",
  "path",
  "skills",
  "skills_hash",
  "skills_revision",
  "skills_synced_at",
  "created_at",
  "updated_at"
)
SELECT
  CASE
    WHEN EXISTS (SELECT 1 FROM "projects" p2 WHERE p2."id" = w."id")
    THEN gen_random_uuid()
    ELSE w."id"
  END,
  w."user_id",
  w."org_id",
  LEFT(COALESCE(NULLIF(BTRIM(w."name"), ''), 'Workspace'), 120),
  (w."archived_at" IS NOT NULL),
  w."archived_at",
  w."connection_id",
  w."path",
  w."skills",
  w."skills_hash",
  w."skills_revision",
  w."skills_synced_at",
  w."created_at",
  w."updated_at"
FROM "workspaces" w
WHERE NOT EXISTS (
  SELECT 1
  FROM "projects" p
  WHERE p."org_id" = w."org_id"
    AND p."user_id" = w."user_id"
    AND p."connection_id" = w."connection_id"
    AND p."path" = w."path"
)
ON CONFLICT ("org_id", "user_id", "connection_id", "path")
  WHERE "connection_id" IS NOT NULL
  DO NOTHING;
--> statement-breakpoint
INSERT INTO "projects" (
  "user_id",
  "org_id",
  "name",
  "connection_id",
  "path",
  "created_at",
  "updated_at"
)
SELECT DISTINCT ON (
  ct."org_id",
  ct."user_id",
  (ct."workspace" ->> 'connectionId')::uuid,
  ct."workspace" ->> 'path'
)
  ct."user_id",
  ct."org_id",
  LEFT(
    COALESCE(
      NULLIF(
        BTRIM(
          regexp_replace(
            regexp_replace(ct."workspace" ->> 'path', '/+$', ''),
            '^.*/',
            ''
          )
        ),
        ''
      ),
      NULLIF(BTRIM(ct."workspace" ->> 'path'), ''),
      'Workspace'
    ),
    120
  ),
  (ct."workspace" ->> 'connectionId')::uuid,
  ct."workspace" ->> 'path',
  ct."created_at",
  ct."updated_at"
FROM "chat_threads" ct
INNER JOIN "computer_use_hosts" h
  ON h."id" = (ct."workspace" ->> 'connectionId')::uuid
  AND h."org_id" = ct."org_id"
  AND h."user_id" = ct."user_id"
WHERE ct."workspace" IS NOT NULL
  AND (ct."workspace" ->> 'connectionId') ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
  AND NOT EXISTS (
    SELECT 1
    FROM "projects" p
    WHERE p."org_id" = ct."org_id"
      AND p."user_id" = ct."user_id"
      AND p."connection_id" = (ct."workspace" ->> 'connectionId')::uuid
      AND p."path" = ct."workspace" ->> 'path'
  )
ORDER BY
  ct."org_id",
  ct."user_id",
  (ct."workspace" ->> 'connectionId')::uuid,
  ct."workspace" ->> 'path',
  ct."updated_at" DESC
ON CONFLICT ("org_id", "user_id", "connection_id", "path")
  WHERE "connection_id" IS NOT NULL
  DO NOTHING;
--> statement-breakpoint
WITH missing AS (
  SELECT
    p."id",
    p."user_id",
    p."org_id",
    p."name",
    p."sort_order",
    p."archived",
    p."last_archived_at",
    p."connection_id",
    p."path",
    p."created_at",
    row_number() OVER (PARTITION BY p."user_id", p."org_id" ORDER BY p."created_at", p."id") AS rn
  FROM "projects" p
  WHERE p."connection_id" IS NOT NULL
    AND NOT EXISTS (
      SELECT 1
      FROM "project_events" pe
      WHERE pe."project_id" = p."id"
        AND pe."kind" = 'created'
    )
),
counts AS (
  SELECT "user_id", "org_id", count(*)::bigint AS cnt
  FROM missing
  GROUP BY "user_id", "org_id"
),
reserved AS (
  INSERT INTO "project_event_sequences" ("user_id", "org_id", "last_seq_id")
  SELECT "user_id", "org_id", cnt FROM counts
  ON CONFLICT ("user_id", "org_id") DO UPDATE
    SET "last_seq_id" = "project_event_sequences"."last_seq_id" + EXCLUDED."last_seq_id"
  RETURNING "user_id", "org_id", "last_seq_id"
)
INSERT INTO "project_events" (
  "id",
  "user_id",
  "org_id",
  "seq_id",
  "project_id",
  "kind",
  "name",
  "sort_order",
  "archived",
  "last_archived_at",
  "connection_id",
  "path",
  "created_at"
)
SELECT
  CASE
    WHEN EXISTS (SELECT 1 FROM "project_events" pe2 WHERE pe2."id" = m."id")
    THEN gen_random_uuid()
    ELSE m."id"
  END,
  m."user_id",
  m."org_id",
  r."last_seq_id" - c.cnt + m.rn,
  m."id",
  'created'::"project_event_kind",
  m."name",
  m."sort_order",
  m."archived",
  m."last_archived_at",
  m."connection_id",
  m."path",
  m."created_at"
FROM missing m
INNER JOIN counts c
  ON c."user_id" = m."user_id" AND c."org_id" = m."org_id"
INNER JOIN reserved r
  ON r."user_id" = m."user_id" AND r."org_id" = m."org_id";
--> statement-breakpoint
WITH target_threads AS (
  SELECT
    ct."id" AS thread_id,
    ct."user_id",
    ct."org_id",
    p."id" AS target_project_id
  FROM "chat_threads" ct
  LEFT JOIN "workspaces" w
    ON w."id" = ct."workspace_id"
    AND w."org_id" = ct."org_id"
    AND w."user_id" = ct."user_id"
  INNER JOIN "projects" p
    ON p."org_id" = ct."org_id"
    AND p."user_id" = ct."user_id"
    AND p."connection_id" = COALESCE(
      w."connection_id",
      CASE
        WHEN ct."workspace" IS NOT NULL
          AND (ct."workspace" ->> 'connectionId') ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
        THEN (ct."workspace" ->> 'connectionId')::uuid
        ELSE NULL
      END
    )
    AND p."path" = COALESCE(w."path", ct."workspace" ->> 'path')
  WHERE (ct."workspace_id" IS NOT NULL OR ct."workspace" IS NOT NULL)
    AND ct."project_id" IS DISTINCT FROM p."id"
),
updated AS (
  UPDATE "chat_threads" ct
  SET "project_id" = tt.target_project_id,
      "updated_at" = timezone('UTC', now())
  FROM target_threads tt
  WHERE ct."id" = tt.thread_id
  RETURNING ct."id" AS thread_id, ct."user_id", ct."org_id", ct."project_id"
),
numbered AS (
  SELECT
    u.thread_id,
    u."user_id",
    u."org_id",
    u."project_id",
    row_number() OVER (PARTITION BY u."user_id", u."org_id" ORDER BY u.thread_id) AS rn
  FROM updated u
),
counts AS (
  SELECT "user_id", "org_id", count(*)::bigint AS cnt
  FROM numbered
  GROUP BY "user_id", "org_id"
),
reserved AS (
  INSERT INTO "chat_thread_event_sequences" ("user_id", "org_id", "last_seq_id")
  SELECT "user_id", "org_id", cnt FROM counts
  ON CONFLICT ("user_id", "org_id") DO UPDATE
    SET "last_seq_id" = "chat_thread_event_sequences"."last_seq_id" + EXCLUDED."last_seq_id"
  RETURNING "user_id", "org_id", "last_seq_id"
)
INSERT INTO "chat_thread_events" (
  "id",
  "user_id",
  "org_id",
  "seq_id",
  "chat_thread_id",
  "kind",
  "project_id",
  "created_at"
)
SELECT
  gen_random_uuid(),
  n."user_id",
  n."org_id",
  r."last_seq_id" - c.cnt + n.rn,
  n.thread_id,
  'project_updated'::"chat_thread_event_kind",
  n."project_id",
  timezone('UTC', now())
FROM numbered n
INNER JOIN counts c
  ON c."user_id" = n."user_id" AND c."org_id" = n."org_id"
INNER JOIN reserved r
  ON r."user_id" = n."user_id" AND r."org_id" = n."org_id";
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
