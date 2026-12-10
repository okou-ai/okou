CREATE TABLE "audit_events" (
	"id" uuid PRIMARY KEY DEFAULT gen_random_uuid() NOT NULL,
	"sequence" bigint GENERATED ALWAYS AS IDENTITY (sequence name "audit_events_sequence_seq" INCREMENT BY 1 MINVALUE 1 MAXVALUE 9223372036854775807 START WITH 1 CACHE 1),
	"org_id" text NOT NULL,
	"user_id" text NOT NULL,
	"type" varchar(32) NOT NULL,
	"action" varchar(64) NOT NULL,
	"outcome" varchar(16) NOT NULL,
	"actor_type" varchar(16) NOT NULL,
	"actor_user_id" text,
	"connector_slug" varchar(64),
	"custom_connector_id" uuid,
	"account_id" uuid,
	"device_id" uuid,
	"connection_id" uuid,
	"connection_kind" varchar(16),
	"thread_id" uuid,
	"run_id" uuid,
	"session_id" text,
	"request_id" uuid,
	"source" text NOT NULL,
	"source_event_id" text,
	"details" jsonb DEFAULT '{}'::jsonb NOT NULL,
	"occurred_at" timestamp DEFAULT clock_timestamp() NOT NULL,
	CONSTRAINT "chk_audit_events_type" CHECK ("audit_events"."type" IN ('connector', 'remote_device')),
	CONSTRAINT "chk_audit_events_outcome" CHECK ("audit_events"."outcome" IN ('success', 'failure', 'denied')),
	CONSTRAINT "chk_audit_events_actor" CHECK ("audit_events"."actor_type" IN ('user', 'agent', 'system')),
	CONSTRAINT "chk_audit_events_details" CHECK (jsonb_typeof("audit_events"."details") = 'object')
);
--> statement-breakpoint
CREATE INDEX "idx_audit_events_owner_sequence" ON "audit_events" USING btree ("org_id","user_id","sequence");--> statement-breakpoint
CREATE INDEX "idx_audit_events_account" ON "audit_events" USING btree ("org_id","user_id","account_id","sequence");--> statement-breakpoint
CREATE INDEX "idx_audit_events_device" ON "audit_events" USING btree ("org_id","user_id","device_id","sequence");--> statement-breakpoint
CREATE INDEX "idx_audit_events_thread" ON "audit_events" USING btree ("org_id","user_id","thread_id","sequence");--> statement-breakpoint
CREATE UNIQUE INDEX "uq_audit_events_source" ON "audit_events" USING btree ("org_id","user_id","source_event_id");
--> statement-breakpoint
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
    COALESCE((event->>'thread_id')::uuid, (SELECT chat_thread_id FROM public.agent_runs
      WHERE id = (event->>'run_id')::uuid AND org_id = event->>'org_id' AND user_id = event->>'user_id')),
    (event->>'run_id')::uuid, event->>'session_id', (event->>'request_id')::uuid,
    event->>'source', event->>'source_event_id', COALESCE(event->'details', '{}'::jsonb),
    COALESCE((event->>'occurred_at')::timestamp, clock_timestamp() AT TIME ZONE 'UTC')
  ) ON CONFLICT (org_id, user_id, source_event_id) DO NOTHING RETURNING id INTO event_id;
  RETURN event_id;
END;
$audit$;

--> statement-breakpoint
-- One finite local deletion; provider revocation remains after commit.
CREATE OR REPLACE FUNCTION public.delete_builtin_connector_local_state(
  p_input jsonb,
  p_clock timestamp without time zone
) RETURNS jsonb
LANGUAGE plpgsql VOLATILE SECURITY INVOKER PARALLEL UNSAFE
AS $connector_deletion$
DECLARE
  organization text := p_input->>'orgId';
  member text := p_input->>'userId';
  slug text := p_input->>'connectorSlug';
  eligibility_at timestamp without time zone :=
    coalesce(p_clock, statement_timestamp() AT TIME ZONE 'UTC');
  source_id uuid := (p_input->>'sourceId')::uuid;
  resolved_id uuid;
  was_default boolean;
  promoted uuid;
  chosen uuid;
  removed uuid;
  early_count bigint;
  late_count bigint := 0;
  at timestamp without time zone;
  automation record;
  prepared jsonb;
  projection_configs jsonb := p_input->'projections';
  existing record;
  policy jsonb;
  revoke_index integer;
  secret_rows jsonb := '[]'::jsonb;
BEGIN
  -- Preserve separate resolution and current-account reads, not a cached row.
  SELECT id INTO resolved_id FROM public.connectors
    WHERE org_id = organization AND user_id = member AND id = source_id
      AND connector_slug = slug;
  IF NOT FOUND THEN
    RETURN jsonb_build_object('kind', 'missing');
  END IF;
  SELECT c.is_default INTO was_default FROM public.connectors AS c
    WHERE c.org_id = organization AND c.user_id = member
      AND c.connector_slug = slug AND c.id = resolved_id LIMIT 1;
  IF NOT FOUND THEN
    RETURN jsonb_build_object('kind', 'missing');
  END IF;
  IF was_default THEN
    SELECT id INTO promoted FROM public.connectors
      WHERE org_id = organization AND user_id = member AND connector_slug = slug
        AND id <> resolved_id
      ORDER BY created_at, id LIMIT 1;
    IF FOUND THEN
      UPDATE public.connectors SET is_default = false, updated_at = clock_timestamp()
        WHERE id = resolved_id;
      UPDATE public.connectors SET is_default = true, updated_at = clock_timestamp()
        WHERE id = promoted;
    END IF;
  END IF;

  -- Replaced and cleared selections are disjoint; both count as resolved.
  WITH affected AS MATERIALIZED (
    SELECT selection.chat_thread_id, (
      SELECT account.id FROM public.connectors AS account
      WHERE account.org_id = organization AND account.user_id = member
        AND account.connector_slug = slug AND account.id <> resolved_id
        AND account.chat_access_allowed
        AND (account.chat_access_expires_at IS NULL OR account.chat_access_expires_at > eligibility_at)
        AND EXISTS (
          SELECT 1 FROM public.chat_threads AS thread
          WHERE thread.id = selection.chat_thread_id AND thread.user_id = member AND thread.org_id = organization
        )
      ORDER BY account.is_default DESC, account.created_at, account.id LIMIT 1
    ) AS connector_id
    FROM public.chat_thread_connector_selections AS selection WHERE selection.connector_id = resolved_id
  ), replaced AS (
    UPDATE public.chat_thread_connector_selections AS selection SET connector_id = affected.connector_id
    FROM affected WHERE selection.chat_thread_id = affected.chat_thread_id
      AND selection.connector_id = resolved_id AND affected.connector_id IS NOT NULL
    RETURNING selection.chat_thread_id
  ), cleared AS (
    DELETE FROM public.chat_thread_connector_selections AS selection USING affected
    WHERE selection.chat_thread_id = affected.chat_thread_id
      AND selection.connector_id = resolved_id AND affected.connector_id IS NULL
    RETURNING selection.chat_thread_id
  ) SELECT (SELECT count(*) FROM replaced) + (SELECT count(*) FROM cleared) INTO early_count;
  IF slug = 'notion' THEN
    at := coalesce(p_clock, date_trunc('milliseconds', clock_timestamp() AT TIME ZONE 'UTC'));
    UPDATE public.notion_workflow_pending_events
      SET status = 'skipped', skip_reason = 'Notion account identity changed before the event was processed',
        processed_at = at, updated_at = at
      WHERE connector_id = resolved_id AND status IN ('pending', 'running');
  END IF;

  IF slug IN ('gmail', 'google-calendar', 'google-meet', 'notion') THEN
    -- Fix the automation-row cursor once; account lookups remain fresh commands.
    FOR automation IN SELECT id, workflow_id, event_type, event_config, event_connector_id
      FROM public.workflow_automations
      WHERE org_id = organization AND owner_user_id = member AND kind = 'event'
        AND ((slug = 'gmail' AND event_type IN ('gmail-new-message', 'gmail-label-applied'))
          OR (slug = 'google-calendar' AND event_type IN ('google-calendar-event-created',
            'google-calendar-event-updated', 'google-calendar-event-cancelled'))
          OR (slug = 'google-meet' AND event_type = 'google-meet-transcript-generated')
          OR (slug = 'notion' AND event_type IN ('notion-child-page-created',
            'notion-database-item-created', 'notion-page-content-updated'))) LOOP
      SELECT account.id INTO chosen FROM public.connectors AS account
      LEFT JOIN public.workflow_user_automation_threads AS thread
        ON thread.org_id = organization AND thread.user_id = member AND thread.workflow_id = automation.workflow_id
      LEFT JOIN public.chat_thread_connector_selections AS selection
        ON selection.chat_thread_id = thread.chat_thread_id AND selection.connector_slug = slug
      WHERE account.org_id = organization AND account.user_id = member AND account.connector_slug = slug
        AND account.id <> resolved_id
        AND account.chat_access_allowed
        AND (account.chat_access_expires_at IS NULL OR account.chat_access_expires_at > eligibility_at)
      ORDER BY (account.id = selection.connector_id) DESC NULLS LAST,
        account.is_default DESC, account.created_at, account.id LIMIT 1;

      IF slug = 'notion' THEN
        IF automation.event_connector_id IS NOT DISTINCT FROM chosen AND chosen IS NULL THEN
          CONTINUE;
        END IF;
        -- TypeScript owns the exact contract parsers, including nested URLs.
        -- Changed/new configurations reject the whole deletion, never reuse a stale template.
        prepared := projection_configs->(automation.id::text);
        IF prepared IS NULL
          OR prepared->>'eventType' IS DISTINCT FROM automation.event_type
          OR prepared->'config' IS DISTINCT FROM coalesce(automation.event_config, 'null'::jsonb) THEN
          RAISE EXCEPTION 'Connector automation configuration changed during deletion' USING ERRCODE = 'P0C01';
        END IF;
        IF automation.event_connector_id IS NOT DISTINCT FROM chosen
          AND (prepared->>'valid')::boolean
          AND automation.event_config->>'connectorId' = chosen::text THEN
          CONTINUE;
        END IF;
        IF chosen IS NOT NULL AND (prepared->>'valid')::boolean THEN
          UPDATE public.workflow_automations SET event_connector_id = chosen,
            event_config = jsonb_set(prepared->'template', '{connectorId}', to_jsonb(chosen::text))
            WHERE id = automation.id;
        ELSIF chosen IS NULL AND automation.event_config IS NOT NULL THEN
          UPDATE public.workflow_automations SET event_connector_id = chosen,
            event_config = automation.event_config WHERE id = automation.id;
        ELSE
          UPDATE public.workflow_automations SET event_connector_id = chosen WHERE id = automation.id;
        END IF;
        at := coalesce(p_clock, date_trunc('milliseconds', clock_timestamp() AT TIME ZONE 'UTC'));
        UPDATE public.notion_workflow_pending_events
          SET status = 'skipped', skip_reason = 'Notion account selection changed before the event was processed',
            processed_at = at, updated_at = at
          WHERE automation_id = automation.id AND status IN ('pending', 'running');
      ELSE
        IF automation.event_connector_id IS NOT DISTINCT FROM chosen THEN
          CONTINUE;
        END IF;
        IF slug = 'gmail' AND automation.event_type = 'gmail-label-applied' THEN
          prepared := projection_configs->(automation.id::text);
          IF prepared IS NULL
            OR prepared->>'eventType' IS DISTINCT FROM automation.event_type
            OR prepared->'config' IS DISTINCT FROM coalesce(automation.event_config, 'null'::jsonb) THEN
            RAISE EXCEPTION 'Connector automation configuration changed during deletion' USING ERRCODE = 'P0C01';
          END IF;
          IF NOT (prepared->>'valid')::boolean THEN
            RAISE EXCEPTION 'Invalid Gmail label automation configuration';
          END IF;
          UPDATE public.workflow_automations SET event_connector_id = chosen,
            event_config = prepared->'template' WHERE id = automation.id;
        ELSIF slug = 'gmail' THEN
          UPDATE public.workflow_automations SET event_connector_id = chosen,
            event_config = automation.event_config WHERE id = automation.id;
        ELSE
          UPDATE public.workflow_automations SET event_connector_id = chosen WHERE id = automation.id;
        END IF;
      END IF;
    END LOOP;
  ELSIF slug = 'google-forms' THEN
    -- Keep Forms' target-row config expression and same-statement cursor removal.
    WITH changed AS (
      UPDATE public.workflow_automations AS target
      SET event_connector_id = desired.connector_id,
        event_config = CASE WHEN desired.connector_id IS NOT NULL
          AND target.event_config->>'connectorId' IS DISTINCT FROM desired.connector_id::text
          THEN jsonb_set(target.event_config, '{connectorId}', to_jsonb(desired.connector_id::text))
          ELSE target.event_config END
      FROM (
        SELECT a.id, (
          SELECT account.id FROM public.connectors AS account
          WHERE account.org_id = organization AND account.user_id = member AND account.connector_slug = slug
            AND account.id <> resolved_id
            AND account.chat_access_allowed
            AND (account.chat_access_expires_at IS NULL OR account.chat_access_expires_at > eligibility_at)
          ORDER BY (account.id = s.connector_id) DESC NULLS LAST,
            account.is_default DESC, account.created_at, account.id LIMIT 1
        ) AS connector_id
        FROM public.workflow_automations AS a
        LEFT JOIN public.workflow_user_automation_threads AS t
          ON t.org_id = a.org_id AND t.user_id = a.owner_user_id AND t.workflow_id = a.workflow_id
        LEFT JOIN public.chat_thread_connector_selections AS s
          ON s.chat_thread_id = t.chat_thread_id AND s.connector_slug = 'google-forms'
        WHERE a.org_id = organization AND a.owner_user_id = member
          AND a.kind = 'event' AND a.event_type = 'google-forms-response-submitted'
      ) AS desired
      WHERE target.id = desired.id AND target.kind = 'event' AND target.event_type = 'google-forms-response-submitted'
        AND (target.event_connector_id IS DISTINCT FROM desired.connector_id
          OR (desired.connector_id IS NOT NULL
            AND target.event_config->>'connectorId' IS DISTINCT FROM desired.connector_id::text))
      RETURNING target.id
    ) DELETE FROM public.google_forms_automation_cursors WHERE automation_id IN (SELECT id FROM changed);
  END IF;

  -- Select the actual current method and opaque receipt after any parent wait.
  SELECT id, auth_method, storage_version, display_name INTO existing FROM public.connectors WHERE id = resolved_id LIMIT 1;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'Claimed connector account disappeared before deletion';
  END IF;
  SELECT value, (ordinality - 1)::integer INTO policy, revoke_index
    FROM jsonb_array_elements(p_input->'revocations') WITH ORDINALITY
    WHERE value->>'authMethod' = existing.auth_method
      AND ((value->>'anyStorageVersion')::boolean
        OR (value->>'storageVersion')::bigint = existing.storage_version)
    LIMIT 1;
  IF FOUND AND (policy->>'invalid')::boolean THEN
    RAISE EXCEPTION 'Connector secret is not declared by the selected auth method';
  END IF;
  IF FOUND AND jsonb_array_length(policy->'names') > 0 THEN
    SELECT coalesce(jsonb_agg(jsonb_build_object('name', s.name, 'encryptedValue', s.encrypted_value)), '[]'::jsonb)
      INTO secret_rows FROM public.secrets AS s
      WHERE s.org_id = organization AND s.user_id = member AND s.type = 'connector'
        AND s.connector_id = existing.id
        AND s.name IN (SELECT jsonb_array_elements_text(policy->'names'))
        AND EXISTS (SELECT 1 FROM public.connectors AS c
          WHERE c.id = existing.id AND c.org_id = organization AND c.user_id = member
            AND c.connector_slug = slug AND c.auth_method = policy->>'authMethod'
            AND c.storage_version = (policy->>'storageVersion')::bigint);
  END IF;
  DELETE FROM public.secrets WHERE connector_id = existing.id;
  DELETE FROM public.variables WHERE connector_id = existing.id;
  SET CONSTRAINTS fk_chat_thread_connector_selections_connector_slug,
    fk_chat_thread_connector_selections_custom_connector DEFERRED;
  DELETE FROM public.connectors WHERE id = existing.id RETURNING id INTO removed;
  IF removed IS NOT NULL AND p_input ? 'auditEvent' THEN
    PERFORM public.append_audit_event((p_input->'auditEvent') || jsonb_build_object(
      'account_id', removed, 'details', jsonb_strip_nulls(jsonb_build_object('displayName', existing.display_name))));
  END IF;
  IF FOUND THEN
    DELETE FROM public.chat_thread_connector_selections WHERE connector_id = removed;
    GET DIAGNOSTICS late_count = ROW_COUNT;
  END IF;
  SET CONSTRAINTS fk_chat_thread_connector_selections_connector_slug,
    fk_chat_thread_connector_selections_custom_connector IMMEDIATE;
  IF removed IS NOT NULL THEN
    DELETE FROM public.google_forms_automation_cursors WHERE automation_id IN (
      SELECT id FROM public.workflow_automations
      WHERE event_type = 'google-forms-response-submitted' AND event_config->>'connectorId' = removed::text
    );
  END IF;
  RETURN jsonb_build_object('kind', 'deleted', 'resolvedSelectionCount', early_count + late_count,
    'promotedDefaultConnectionId', promoted, 'revokeIndex', revoke_index, 'secretRows', secret_rows);
END;
$connector_deletion$;
