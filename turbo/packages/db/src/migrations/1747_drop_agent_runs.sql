-- Drop the last two per-Run tables.
-- agent_runs: #55729 (14ce147) removed every API read and every Run state
-- write of the table; active_agent_runs is the only stored Run state, and no
-- foreign key, trigger, view or function references agent_runs. The only
-- statement left in a draining or rolled-back API is the threadless history
-- DELETE in the cleanup cron; it fails per candidate inside its settle and is
-- logged, and releaseStaleTerminalActiveAgentRuns$ still releases the active
-- row.
-- chat_output_materializations: migration 1746 and its API keep the latest
-- result on active_agent_runs, read it from the terminal snapshot and no
-- longer read or write this table; its rows go with it. It has no foreign keys
-- since 1738.
-- The run-history-tables-dropped-api rollback floor excludes every API that
-- still uses either table. RESTRICT fails instead of silently dropping an
-- unexpected dependent. agent_runs' own chat_thread_id -> chat_threads ON
-- DELETE SET NULL foreign key goes with it, so its DROP briefly takes ACCESS
-- EXCLUSIVE on chat_threads too, under the default 1s lock_timeout; the drops
-- run last so that lock is held only until the transaction commits.
-- Same body as src/functions/delete-chat-thread-content.sql; only the comment
-- about retained agent_runs history changes.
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

  DELETE FROM public.chat_threads WHERE id = owned_thread.id
  RETURNING id INTO deleted_id;

  IF deleted_id IS NOT NULL THEN
    -- This is a separate command, after all parent DELETE FK AFTER work.
    -- A duplicate event ID still consumes its reservation, as before.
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
    FROM reserved
    ON CONFLICT (id) DO NOTHING;
  END IF;

  RETURN jsonb_build_object('deleted', deleted_id IS NOT NULL,
    'activeRuns', active_runs, 'disabledAutomations', disabled_automations);
END;
$chat_thread_deletion$;
--> statement-breakpoint
-- Delete processed usage_event rows that compaction never consumes. The
-- compaction cron rolls a processed row into usage_event_hourly_rollup once
-- processed_at is older than the hour-aligned four-day cutoff below, but skips
-- rows with a billing_error, so those rows stay in usage_event forever.
-- Production (2026-12-11T12:02Z) held 51 such rows, all fallback_pricing or
-- missing_pricing, created on 2026-04-23 and 2026-09-05. They are deleted, not
-- rolled up. Pending rows, rows inside the window and compactable rows
-- (billing_error IS NULL) are untouched, so no rollup row changes; usage
-- history for those two days loses the deleted rows' 1,260 credits, which the
-- owner accepted. The cutoff is computed at execution time exactly as the cron
-- computes it.
DELETE FROM "usage_event"
WHERE "status" = 'processed'
  AND "billing_error" IS NOT NULL
  AND "created_at" < date_trunc('hour', timezone('UTC', statement_timestamp())) - interval '4 days'
  AND "processed_at" < date_trunc('hour', timezone('UTC', statement_timestamp())) - interval '4 days'
  -- Same settlement-key retention as compaction: keep a row whose idempotency
  -- key an in-flight or recently completed image job can still settle.
  AND NOT EXISTS (
    SELECT 1 FROM "built_in_generation_jobs" AS job
    WHERE job."request"->'__openAiImageSettlement'->'usageKeys' ? "usage_event"."idempotency_key"::text
      AND (job."status" IN ('queued', 'running')
        OR job."completed_at" >= date_trunc('hour', timezone('UTC', statement_timestamp())) - interval '4 days')
  );--> statement-breakpoint
DROP TABLE "chat_output_materializations" RESTRICT;--> statement-breakpoint
DROP TABLE "agent_runs" RESTRICT;
