ALTER TABLE "computer_use_hosts" ADD COLUMN "has_local_agent_session" boolean DEFAULT false NOT NULL;--> statement-breakpoint
CREATE INDEX "idx_computer_use_hosts_with_sessions" ON "computer_use_hosts" USING btree ("org_id","user_id","id") WHERE has_local_agent_session AND revoked_at IS NULL;
--> statement-breakpoint
-- Omit the new attribute on older rows. Both capture and replay treat
-- absence as false. Only a new device writer can produce the first true.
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
$directory$;
--> statement-breakpoint
-- Retire the two capability hints without retaining their history in
-- either projection. Publish the sanitized row before editing the history
-- so clients with a cached directory advance past the old capabilities.
UPDATE computer_use_hosts
SET supported_capabilities = supported_capabilities - ARRAY['node.agent.v1','node.agent.catalog.v1']
WHERE supported_capabilities ?| ARRAY['node.agent.v1','node.agent.catalog.v1']
RETURNING public.remote_device_mutation(computer_use_hosts, false);
--> statement-breakpoint
UPDATE remote_device_events
SET payload = jsonb_set(payload, '{supportedCapabilities}',
  (payload->'supportedCapabilities') - ARRAY['node.agent.v1','node.agent.catalog.v1'])
WHERE (payload->'supportedCapabilities') ?| ARRAY['node.agent.v1','node.agent.catalog.v1'];
--> statement-breakpoint
UPDATE remote_device_snapshots s
SET rows = (SELECT jsonb_object_agg(key, jsonb_set(value, '{supportedCapabilities}',
  (value->'supportedCapabilities') - ARRAY['node.agent.v1','node.agent.catalog.v1']))
  FROM jsonb_each(s.rows))
WHERE EXISTS (SELECT 1 FROM jsonb_each(s.rows)
  WHERE (value->'supportedCapabilities') ?| ARRAY['node.agent.v1','node.agent.catalog.v1']);
