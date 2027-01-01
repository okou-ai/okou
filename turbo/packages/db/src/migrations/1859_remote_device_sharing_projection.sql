-- okou:after-api-promotion
-- Project owned sharing scope into personal device event sourcing once all
-- serving API instances accept the optional sharing field on RemoteDeviceRow.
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
-- okou:after-api-promotion
-- Publish updated directory rows for active managed or shared hosts so clients
-- with an existing cursor advance to receive the sharing projection.
SELECT public.remote_device_mutation(h, false)
FROM public.computer_use_hosts h
WHERE h.revoked_at IS NULL
  AND (
    (h.host_kind = 'standalone' AND h.supported_capabilities ? 'node.team.v1')
    OR EXISTS (SELECT 1 FROM public.remote_shares s WHERE s.connection_id = h.id)
  );
