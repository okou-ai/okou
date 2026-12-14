-- Called explicitly by audited SQL mutations, never by a trigger.
CREATE OR REPLACE FUNCTION public.append_audit_event(event jsonb)
RETURNS uuid LANGUAGE plpgsql VOLATILE AS $audit$
DECLARE event_id uuid;
BEGIN
  INSERT INTO public.audit_events (
    org_id, user_id, type, action, outcome, actor_type, actor_user_id,
    connector_slug, custom_connector_id, account_id, device_id, connection_id, connection_kind,
    thread_id, run_id, session_id, request_id, source, source_event_id, details, occurred_at
  ) VALUES (
    event->>'org_id', event->>'user_id', event->>'type', event->>'action', event->>'outcome', event->>'actor_type', event->>'actor_user_id',
    event->>'connector_slug', (event->>'custom_connector_id')::uuid, (event->>'account_id')::uuid,
    (event->>'device_id')::uuid, (event->>'connection_id')::uuid, event->>'connection_kind',
    COALESCE((event->>'thread_id')::uuid, (SELECT chat_thread_id FROM public.active_agent_runs
      WHERE run_id = (event->>'run_id')::uuid AND org_id = event->>'org_id' AND user_id = event->>'user_id'),
      -- A claimed turn input shares its Run ID and outlives the active row.
      (SELECT chat_thread_id FROM public.chat_events
      WHERE id = (event->>'run_id')::uuid AND run_id = (event->>'run_id')::uuid
        AND org_id = event->>'org_id' AND user_id = event->>'user_id')),
    (event->>'run_id')::uuid, event->>'session_id', (event->>'request_id')::uuid,
    event->>'source', event->>'source_event_id', COALESCE(event->'details', '{}'::jsonb),
    COALESCE((event->>'occurred_at')::timestamp, clock_timestamp() AT TIME ZONE 'UTC')
  ) ON CONFLICT (org_id, user_id, source_event_id) DO NOTHING RETURNING id INTO event_id;
  RETURN event_id;
END;
$audit$;
