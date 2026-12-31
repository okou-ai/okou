CREATE TABLE "connector_event_sequences" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"last_seq_id" bigint NOT NULL,
	CONSTRAINT "connector_event_sequences_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
CREATE TABLE "connector_events" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"seq_id" bigint NOT NULL,
	"row_id" uuid NOT NULL,
	"payload" jsonb,
	"created_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "connector_events_user_id_org_id_seq_id_pk" PRIMARY KEY("user_id","org_id","seq_id")
);
--> statement-breakpoint
CREATE TABLE "connector_permission_event_sequences" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"last_seq_id" bigint NOT NULL,
	CONSTRAINT "connector_permission_event_sequences_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
CREATE TABLE "connector_permission_events" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"seq_id" bigint NOT NULL,
	"row_id" uuid NOT NULL,
	"payload" jsonb,
	"created_at" timestamp DEFAULT now() NOT NULL,
	CONSTRAINT "connector_permission_events_user_id_org_id_seq_id_pk" PRIMARY KEY("user_id","org_id","seq_id")
);
--> statement-breakpoint
CREATE TABLE "connector_permission_snapshots" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"through_seq" bigint NOT NULL,
	"rows" jsonb NOT NULL,
	CONSTRAINT "connector_permission_snapshots_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
CREATE TABLE "connector_snapshots" (
	"user_id" text NOT NULL,
	"org_id" text NOT NULL,
	"through_seq" bigint NOT NULL,
	"rows" jsonb NOT NULL,
	CONSTRAINT "connector_snapshots_user_id_org_id_pk" PRIMARY KEY("user_id","org_id")
);
--> statement-breakpoint
CREATE INDEX "connector_events_pending" ON "connector_events" USING btree ("created_at");--> statement-breakpoint
CREATE INDEX "connector_permission_events_pending" ON "connector_permission_events" USING btree ("created_at");
--> statement-breakpoint
CREATE OR REPLACE FUNCTION public.connector_directory_row(r public.connectors)
RETURNS jsonb LANGUAGE sql STABLE STRICT PARALLEL SAFE AS $directory$
  SELECT jsonb_build_object(
    'id', r.id,
    'connectorSlug', r.connector_slug,
    'displayName', r.display_name,
    'externalEmail', r.external_email,
    'externalUsername', r.external_username,
    'externalId', r.external_id,
    'authMethod', r.auth_method,
    'isDefault', r.is_default,
    'chatAccessAllowed', r.chat_access_allowed,
    'chatAccessExpiresAt', to_char(r.chat_access_expires_at, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'needsReconnect', r.needs_reconnect,
    'reconnectReason', r.reconnect_reason,
    'createdAt', to_char(r.created_at, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'updatedAt', to_char(r.updated_at, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
  )
$directory$;
--> statement-breakpoint
-- Run from RETURNING so an unmodified row cannot reserve a sequence.
CREATE OR REPLACE FUNCTION public.connector_mutation(r public.connectors, removed boolean)
RETURNS bigint LANGUAGE plpgsql VOLATILE STRICT SECURITY INVOKER AS $mutation$
DECLARE
  position_id bigint;
BEGIN
  IF r.connector_slug IS NULL THEN RETURN NULL; END IF;
  INSERT INTO public.connector_event_sequences (user_id, org_id, last_seq_id)
  VALUES (r.user_id, r.org_id, 1)
  ON CONFLICT (user_id, org_id) DO UPDATE
    SET last_seq_id = public.connector_event_sequences.last_seq_id + 1
  RETURNING last_seq_id INTO position_id;

  INSERT INTO public.connector_events (user_id, org_id, seq_id, row_id, payload)
  VALUES (r.user_id, r.org_id, position_id, r.id,
    CASE WHEN NOT removed THEN public.connector_directory_row(r) END);
  RETURN position_id;
END;
$mutation$;
--> statement-breakpoint
CREATE OR REPLACE FUNCTION public.connector_permission_directory_row(r public.connector_permission_grants)
RETURNS jsonb LANGUAGE sql STABLE STRICT PARALLEL SAFE AS $directory$
  SELECT jsonb_build_object(
    'id', r.id,
    'connectorSlug', r.connector_slug,
    'permission', r.permission,
    'action', r.action,
    'expiresAt', to_char(r.expires_at, 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
  )
$directory$;
--> statement-breakpoint
-- Run from RETURNING so an unmodified row cannot reserve a sequence.
CREATE OR REPLACE FUNCTION public.connector_permission_mutation(r public.connector_permission_grants, removed boolean)
RETURNS bigint LANGUAGE plpgsql VOLATILE STRICT SECURITY INVOKER AS $mutation$
DECLARE
  position_id bigint;
BEGIN
  IF r.connector_slug IS NULL THEN RETURN NULL; END IF;
  INSERT INTO public.connector_permission_event_sequences (user_id, org_id, last_seq_id)
  VALUES (r.user_id, r.org_id, 1)
  ON CONFLICT (user_id, org_id) DO UPDATE
    SET last_seq_id = public.connector_permission_event_sequences.last_seq_id + 1
  RETURNING last_seq_id INTO position_id;

  INSERT INTO public.connector_permission_events (user_id, org_id, seq_id, row_id, payload)
  VALUES (r.user_id, r.org_id, position_id, r.id,
    CASE WHEN NOT removed THEN public.connector_permission_directory_row(r) END);
  RETURN position_id;
END;
$mutation$;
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
  stream_seq bigint;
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
        WHERE id = resolved_id RETURNING public.connector_mutation(connectors, false) INTO stream_seq;
      UPDATE public.connectors SET is_default = true, updated_at = clock_timestamp()
        WHERE id = promoted RETURNING public.connector_mutation(connectors, false) INTO stream_seq;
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

  IF slug = 'gmail' AND p_input->>'pinGmail' = 'true' THEN
    -- The owner must explicitly choose another mailbox before re-enabling.
    UPDATE public.workflow_automations
      SET event_connector_id = NULL, enabled = false,
          event_config = event_config - 'resolvedLabelId',
          updated_at = eligibility_at
      WHERE org_id = organization AND owner_user_id = member AND kind = 'event'
        AND event_type IN ('gmail-new-message', 'gmail-label-applied')
        AND event_connector_id = resolved_id;
  ELSIF slug IN ('gmail', 'google-calendar', 'google-meet', 'notion') THEN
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
  DELETE FROM public.connectors WHERE id = existing.id RETURNING id, public.connector_mutation(connectors, true) INTO removed, stream_seq;
  IF removed IS NOT NULL THEN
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
