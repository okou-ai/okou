-- Use the same allowlist for capture and publication. Capability order is not
-- significant. Never serialize the host row (credentials, addresses, skills).
CREATE OR REPLACE FUNCTION public.remote_device_directory_row(h public.computer_use_hosts)
RETURNS jsonb LANGUAGE sql STABLE STRICT PARALLEL SAFE AS $directory$
  SELECT jsonb_build_object(
    'id', h.id, 'displayName', h.display_name, 'hostKind', h.host_kind,
    'appVersion', h.app_version, 'osVersion', h.os_version,
    'supportedCapabilities', ARRAY(
      SELECT DISTINCT capability COLLATE "C"
      FROM jsonb_array_elements_text(h.supported_capabilities) AS c(capability)
      WHERE capability NOT IN ('node.agent.v1', 'node.agent.catalog.v1')
      ORDER BY 1
    )
  ) || CASE WHEN h.has_local_agent_session THEN '{"hasLocalAgentSession":true}'::jsonb
            ELSE '{}'::jsonb END
    || COALESCE(
         (SELECT CASE
            WHEN s.organization THEN '{"sharing":{"scope":"organization"}}'::jsonb
            ELSE jsonb_build_object('sharing', jsonb_build_object('scope', 'members', 'userIds', to_jsonb(s.members)))
          END
          FROM public.remote_shares s WHERE s.connection_id = h.id),
         CASE WHEN h.host_kind = 'standalone' AND h.supported_capabilities ? 'node.team.v1'
              THEN '{"sharing":{"scope":"private"}}'::jsonb
              ELSE '{}'::jsonb END
       )
$directory$;
--> statement-breakpoint
-- Called in RETURNING after the write owns the host. A fresh read inside
-- this volatile function sees the preceding writer even on concurrent upsert.
CREATE OR REPLACE FUNCTION public.remote_device_mutation(h public.computer_use_hosts, removed boolean)
RETURNS bigint LANGUAGE plpgsql VOLATILE STRICT SECURITY INVOKER AS $mutation$
DECLARE
  next_payload jsonb;
  previous_payload jsonb;
  position_id bigint;
BEGIN
  IF NOT removed AND h.revoked_at IS NULL THEN
    next_payload := public.remote_device_directory_row(h);
    -- Look up the latest published image. Once events expire the checkpoint
    -- remains authoritative for this id. Read both in one MVCC snapshot.
    SELECT latest.payload INTO previous_payload FROM (
      (SELECT e.seq_id, e.payload FROM public.remote_device_events e
       WHERE e.device_id = h.id AND e.user_id = h.user_id AND e.org_id = h.org_id
       ORDER BY e.seq_id DESC LIMIT 1)
      UNION ALL
      SELECT s.through_seq, s.rows -> h.id::text FROM public.remote_device_snapshots s
       WHERE s.user_id = h.user_id AND s.org_id = h.org_id
    ) latest ORDER BY latest.seq_id DESC LIMIT 1;
    IF previous_payload = next_payload THEN
      RETURN NULL;
    END IF;
  END IF;

  INSERT INTO public.remote_device_event_sequences (user_id, org_id, last_seq_id)
  VALUES (h.user_id, h.org_id, 1)
  ON CONFLICT (user_id, org_id) DO UPDATE
    SET last_seq_id = public.remote_device_event_sequences.last_seq_id + 1
  RETURNING last_seq_id INTO position_id;

  INSERT INTO public.remote_device_events (user_id, org_id, seq_id, device_id, payload)
  VALUES (h.user_id, h.org_id, position_id, h.id, next_payload);
  RETURN position_id;
END;
$mutation$;
