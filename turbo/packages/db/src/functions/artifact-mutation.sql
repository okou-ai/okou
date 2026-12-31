-- Both the baseline and RETURNING use exactly the same single-table projection.
CREATE OR REPLACE FUNCTION public.artifact_directory_row(a public.artifacts)
RETURNS jsonb LANGUAGE sql STABLE STRICT PARALLEL SAFE AS $directory$
  SELECT jsonb_build_object(
    'threadId', a.chat_thread_id,
    'artifact', jsonb_strip_nulls(jsonb_build_object(
      'id', a.id, 'title', a.title,
      'kind', CASE
        WHEN a.kind='file' AND a.logical_key NOT LIKE 'shared-thread:%'
          AND lower(a.title) LIKE '%.pptx' THEN 'presentation'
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
-- Explicit RETURNING expression, never a trigger. No matching row means no
-- reservation. The sequence row serializes commits only within one directory.
CREATE OR REPLACE FUNCTION public.artifact_mutation(a public.artifacts, removed boolean)
RETURNS bigint LANGUAGE plpgsql VOLATILE STRICT SECURITY INVOKER AS $mutation$
DECLARE
  owner_id text := CASE WHEN a.logical_key LIKE 'shared-thread:%'
    THEN regexp_replace(a.author_user_id, '^shared-thread-artifact:', '')
    ELSE a.author_user_id END;
  position_id bigint;
BEGIN
  INSERT INTO public.artifact_event_sequences (user_id, org_id, last_seq_id)
  VALUES (owner_id, a.org_id, 1)
  ON CONFLICT (user_id, org_id) DO UPDATE
    SET last_seq_id = public.artifact_event_sequences.last_seq_id + 1
  RETURNING last_seq_id INTO position_id;

  INSERT INTO public.artifact_events (user_id, org_id, seq_id, artifact_id, payload)
  VALUES (owner_id, a.org_id, position_id, a.id,
    CASE WHEN NOT removed AND a.deleted_at IS NULL THEN public.artifact_directory_row(a) END);
  RETURN position_id;
END;
$mutation$;
