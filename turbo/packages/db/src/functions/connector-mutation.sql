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
