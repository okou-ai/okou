CREATE TABLE "artifact_event_sequences" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"last_seq_id" bigint NOT NULL,
	CONSTRAINT "artifact_event_sequences_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
CREATE TABLE "artifact_events" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"seq_id" bigint NOT NULL,
	"artifact_id" uuid NOT NULL,
	"payload" jsonb,
	"created_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "artifact_events_user_id_org_id_seq_id_pk" PRIMARY KEY("user_id","org_id","seq_id")
);
--> statement-breakpoint
CREATE TABLE "artifact_snapshots" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"through_seq" bigint NOT NULL,
	"object_key" text NOT NULL,
	"content_digest" text NOT NULL,
	CONSTRAINT "artifact_snapshots_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
ALTER TABLE "chat_thread_snapshot_gc_state" DROP CONSTRAINT "chat_thread_snapshot_gc_prefix_check";--> statement-breakpoint
CREATE INDEX "artifact_events_expiry" ON "artifact_events" USING btree ("created_at");--> statement-breakpoint
CREATE INDEX "artifact_snapshots_object" ON "artifact_snapshots" USING btree ("object_key");--> statement-breakpoint
ALTER TABLE "chat_thread_snapshot_gc_state" ADD CONSTRAINT "chat_thread_snapshot_gc_prefix_check" CHECK ("chat_thread_snapshot_gc_state"."prefix" ~ '^(chat-thread|project|artifact)-snapshots/v1/[0-9a-f]{2}$');
--> statement-breakpoint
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
--> statement-breakpoint
CREATE OR REPLACE FUNCTION public.delete_chat_thread_content(
  p_thread_id uuid,
  p_user_id text,
  p_org_id text,
  p_event_id text,
  p_automation_updated_at timestamp without time zone
) RETURNS jsonb
LANGUAGE plpgsql
VOLATILE
SECURITY INVOKER
PARALLEL UNSAFE
AS $chat_thread_deletion$
DECLARE
  authorized_id uuid;
  owned_thread record;
  active_runs jsonb;
  disabled_automations jsonb;
  deleted_id uuid;
  detached_count bigint;
BEGIN
  SELECT thread.id INTO authorized_id
  FROM public.chat_threads AS thread
  WHERE thread.id = p_thread_id AND thread.user_id = p_user_id
    AND thread.org_id = p_org_id;
  IF NOT FOUND THEN
    RETURN jsonb_build_object('deleted', false, 'activeRuns', '[]'::jsonb,
      'disabledAutomations', '[]'::jsonb);
  END IF;

  -- Active rows precede the Thread, as in native-session binding.
  PERFORM active.run_id FROM public.active_agent_runs AS active
  WHERE active.chat_thread_id = p_thread_id
  ORDER BY active.run_id FOR NO KEY UPDATE;
  PERFORM sequence.chat_thread_id FROM public.chat_event_sequences AS sequence
  WHERE sequence.chat_thread_id = p_thread_id FOR UPDATE;

  SELECT thread.id INTO owned_thread
  FROM public.chat_threads AS thread
  WHERE thread.id = p_thread_id AND thread.user_id = p_user_id
    AND thread.org_id = p_org_id
  FOR UPDATE;
  IF NOT FOUND THEN
    RETURN jsonb_build_object('deleted', false, 'activeRuns', '[]'::jsonb,
      'disabledAutomations', '[]'::jsonb);
  END IF;

  -- The strong parent fence waited for uncommitted FK attachments. Lock and
  -- observe again using the next snapshot, including those committed writers.
  -- Launch inserts the active row with its claimed chat event, and every
  -- status transition locks that active row first.
  PERFORM active.run_id FROM public.active_agent_runs AS active
  WHERE active.chat_thread_id = owned_thread.id
  ORDER BY active.run_id FOR NO KEY UPDATE;
  SELECT COALESCE(jsonb_agg(jsonb_build_object(
    'runId', run.run_id, 'orgId', run.org_id
  )), '[]'::jsonb) INTO active_runs
  FROM public.active_agent_runs AS run
  WHERE run.chat_thread_id = owned_thread.id AND run.user_id = p_user_id
    AND run.status IN ('pending', 'running')
    AND run.trigger_source IS NOT NULL;

  WITH disabled AS (
    UPDATE public.workflow_automations AS automation
    SET enabled = false, next_run_at = NULL,
      updated_at = COALESCE(p_automation_updated_at,
        date_trunc('milliseconds', clock_timestamp() AT TIME ZONE 'UTC'))
    WHERE automation.owner_user_id = p_user_id AND automation.enabled = true
      AND automation.workflow_id IN (
        SELECT binding.workflow_id FROM public.workflow_user_automation_threads AS binding
        WHERE binding.user_id = p_user_id AND binding.chat_thread_id = owned_thread.id
      )
    RETURNING org_id, owner_user_id, event_type, event_config, event_connector_id
  )
  SELECT COALESCE(jsonb_agg(jsonb_build_object(
    'orgId', disabled.org_id,
    'ownerUserId', disabled.owner_user_id,
    'eventType', disabled.event_type,
    'eventConfig', disabled.event_config,
    'eventConnectorId', disabled.event_connector_id
  )), '[]'::jsonb) INTO disabled_automations FROM disabled;

  -- Keep the original FK-free search projection and its watermark-first
  -- cleanup. An outgoing projector's race retains its existing repair anchor.
  DELETE FROM public.chat_event_search_message_watermarks
  WHERE chat_thread_id = owned_thread.id;
  DELETE FROM public.chat_event_search_messages
  WHERE chat_thread_id = owned_thread.id;

  -- Detach in-flight Runs so they never report a removed Thread.
  UPDATE public.active_agent_runs SET chat_thread_id = NULL
  WHERE chat_thread_id = owned_thread.id;
  UPDATE public.workflow_user_automation_threads SET chat_thread_id = NULL
  WHERE chat_thread_id = owned_thread.id;

  -- Publish the lost source explicitly before the FK can silently set it null.
  WITH detached AS (
    UPDATE public.artifacts SET chat_thread_id = NULL
    WHERE chat_thread_id = owned_thread.id
    RETURNING public.artifact_mutation(artifacts, false)
  )
  SELECT count(*) INTO detached_count FROM detached;

  DELETE FROM public.chat_threads WHERE id = owned_thread.id
  RETURNING id INTO deleted_id;

  IF deleted_id IS NOT NULL THEN
    -- This is a separate command, after all parent DELETE FK AFTER work.
    -- A replay finds no parent above. A collision on a real DELETE must
    -- abort the deletion, its dependent writes and its reservation.
    WITH reserved AS (
      INSERT INTO public.chat_thread_event_sequences (user_id, org_id, last_seq_id)
      VALUES (p_user_id, p_org_id, 1)
      ON CONFLICT (user_id, org_id) DO UPDATE
      SET last_seq_id = public.chat_thread_event_sequences.last_seq_id + 1
      RETURNING last_seq_id
    )
    INSERT INTO public.chat_thread_events (
      id, user_id, org_id, seq_id, chat_thread_id, kind, title, pin_order, muted, hidden, selected_model,
      model_settings, model_settings_patch, service_tier, created_at
    )
    SELECT COALESCE(p_event_id, gen_random_uuid()::text)::uuid,
      p_user_id, p_org_id, reserved.last_seq_id, owned_thread.id,
      'deleted'::public.chat_thread_event_kind,
      NULL, NULL, NULL, NULL, NULL,
      NULL::jsonb, NULL::jsonb, NULL, timezone('UTC', now())
    FROM reserved;
  END IF;

  RETURN jsonb_build_object('deleted', deleted_id IS NOT NULL,
    'activeRuns', active_runs, 'disabledAutomations', disabled_automations);
END;
$chat_thread_deletion$;
