CREATE VIEW "public"."remote_computer_services" WITH (security_invoker = true) AS (
  WITH decisions AS (
    SELECT g.connection_id, h.user_id, g.service AS operation, g.action, g.expires_at,
      h.supported_capabilities @> '["node.resources.v1"]'::jsonb AS resources,
      h.supported_capabilities @> '["node.screen.v2"]'::jsonb AS desktop
    FROM remote_service_grants g JOIN computer_use_hosts h ON h.id = g.connection_id
    UNION ALL
    SELECT connection_id, user_id, service, action, expires_at, false, false
    FROM remote_member_grants
    UNION ALL
    -- Device-wide legacy grants include forwarding but predate resources.
    SELECT h.id, h.user_id, 'forward', 'allow', h.access_expires_at, false, false
    FROM computer_use_hosts h
    WHERE h.access_allowed AND NOT EXISTS (
      SELECT 1 FROM remote_service_grants g WHERE g.connection_id = h.id
    )
  ), applicable AS (
    SELECT *, CASE WHEN operation = 'forward' THEN 'network' ELSE 'control' END AS service
    FROM decisions
    WHERE (operation <> 'desktop' OR desktop) AND (operation <> 'resources' OR resources)
  )
  SELECT connection_id, user_id, service,
    CASE WHEN bool_or(action = 'deny') THEN 'deny'
         WHEN bool_and(action = 'allow') AND count(*) =
           CASE WHEN service = 'network' THEN 1 ELSE 2 + desktop::int + resources::int END
           THEN 'allow'
         ELSE 'ask' END AS action,
    min(expires_at) AS expires_at
  FROM applicable
  GROUP BY connection_id, user_id, service, desktop, resources
);