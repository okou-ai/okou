-- Both the baseline and RETURNING use exactly the same single-table projection.
CREATE OR REPLACE FUNCTION public.artifact_directory_row(a public.artifacts)
RETURNS jsonb LANGUAGE sql STABLE STRICT PARALLEL SAFE AS $directory$
  SELECT jsonb_build_object(
    'threadId', a.chat_thread_id,
    'artifact', jsonb_strip_nulls(jsonb_build_object(
      'id', a.id, 'title', a.title,
      'kind', CASE
        WHEN a.kind='file' AND a.logical_key NOT LIKE 'shared-thread:%'
          AND a.category='presentation' THEN 'presentation'
        WHEN a.kind='file' AND a.logical_key LIKE 'shared-thread:%' THEN 'shared-thread'
        ELSE coalesce(a.display_kind, a.kind) END,
      'sharedThreadId', CASE WHEN a.logical_key LIKE 'shared-thread:%' THEN a.entity_id END,
      'sourceUrl', a.source_url, 'aliasUrl', a.alias_url,
      'visibility', a.visibility, 'category', coalesce(a.category, 'other'),
      'createdAt', to_char(a.created_at, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
      'updatedAt', to_char(a.updated_at, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
    )) || jsonb_build_object('thumbnail', a.thumbnail)
  )
$directory$;
--> statement-breakpoint
-- okou:after-api-promotion
-- Run after the filename-based preview clients and the old completion writers drain.
-- Only unchanged agent storage names. Leave imported files, named publications
-- and conversation snapshots alone. The directory event refreshes old checkpoints.
-- okou:batch-by-uuid
WITH batch AS MATERIALIZED (
  SELECT id, org_id, author_user_id, kind, entity_id, title, logical_key, deleted_at
  FROM artifacts
  WHERE ($1::uuid IS NULL OR id > $1::uuid)
  ORDER BY id LIMIT 1000
), candidates AS MATERIALIZED (
  SELECT id, org_id, author_user_id, kind, entity_id, title FROM batch
  WHERE deleted_at IS NULL AND kind IN ('file', 'image')
    AND logical_key NOT LIKE 'shared-thread:%'
    AND title ~ '^((exec-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12})|image-[a-f0-9]{8})[.][a-zA-Z0-9]+$'
), originals AS (
  SELECT b.id, b.title FROM candidates b
  LEFT JOIN image_artifacts i ON b.kind = 'image' AND i.id = b.entity_id
  JOIN files f ON f.id = CASE WHEN b.kind = 'image' THEN i.file_id ELSE b.entity_id END
    AND f.owner_user_id = b.author_user_id AND f.org_id = b.org_id
    AND f.origin = 'agent' AND f.deleted_at IS NULL AND f.filename = b.title
  WHERE b.title LIKE 'exec-%'
    OR (b.kind = 'image' AND split_part(b.title, '.', 1) = 'image-' || left(f.id::text, 8))
), changed AS (
  UPDATE artifacts a SET title =
    CASE WHEN a.category IS NULL OR a.category = 'other' THEN 'File'
      ELSE initcap(a.category) END || ' · ' || to_char(a.created_at, 'YYYY-MM-DD HH24:MI "UTC"'),
    updated_at = now() AT TIME ZONE 'UTC'
  FROM originals o
  WHERE a.id = o.id AND a.title = o.title AND a.deleted_at IS NULL
  RETURNING public.artifact_mutation(a, false)
)
SELECT (SELECT id FROM batch ORDER BY id DESC LIMIT 1) AS next_cursor;
