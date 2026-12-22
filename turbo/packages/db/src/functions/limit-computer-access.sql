-- The caller holds the organization policy row for update. VOLATILE gives
-- these writes a fresh snapshot after waiting for in-flight grant writers.
CREATE OR REPLACE FUNCTION public.revoke_capped_computer_access(p_org_id text, p_deadline timestamp)
RETURNS jsonb LANGUAGE sql VOLATILE STRICT AS $revoke$
  -- Keep every grant key outside the locking query. After a concurrent
  -- reconnect, rechecking a locked join can lose sibling grants.
  WITH targets AS MATERIALIZED (
    SELECT h.id, g.user_id, g.service
    FROM public.computer_use_hosts AS h
    JOIN (
      SELECT connection_id, NULL::text AS user_id, service, action, expires_at
      FROM public.remote_service_grants
      UNION ALL
      SELECT connection_id, user_id, service, action, expires_at
      FROM public.remote_member_grants
    ) AS g ON g.connection_id = h.id
    WHERE h.org_id = p_org_id AND g.action = 'allow'
      AND (g.expires_at IS NULL OR g.expires_at > p_deadline)
  ), hosts AS MATERIALIZED (
    -- Lock each parent once before its grants and use the locked generation
    -- for notifications. A fresh scan would see the pre-reconnect snapshot.
    SELECT * FROM (
      SELECT id, user_id, status, revoked_at, connection_generation,
        access_allowed AND (access_expires_at IS NULL OR access_expires_at > p_deadline) AS legacy
      FROM public.computer_use_hosts WHERE org_id = p_org_id
    ) AS h
    WHERE h.legacy OR h.id IN (SELECT id FROM targets)
    FOR NO KEY UPDATE OF h
  ), owner_grants AS (
    UPDATE public.remote_service_grants AS g
    SET expires_at = p_deadline
    FROM targets AS t JOIN hosts AS h ON h.id = t.id
    WHERE t.user_id IS NULL AND g.connection_id = t.id AND g.service = t.service
    RETURNING g.connection_id, g.service
  ), owner_changes AS (
    -- Update each host once. Device-wide legacy access includes forwarding.
    SELECT connection_id, bool_or(legacy) AS legacy,
      bool_or(control)::int AS control, bool_or(network)::int AS network
    FROM (
      SELECT connection_id, false AS legacy,
        service <> 'forward' AS control, service = 'forward' AS network
      FROM owner_grants
      UNION ALL
      SELECT id, true, true, true FROM hosts WHERE legacy
    ) AS shortened
    GROUP BY connection_id
  ), owners AS (
    UPDATE public.computer_use_hosts AS h
    SET access_expires_at = CASE WHEN c.legacy THEN p_deadline ELSE h.access_expires_at END,
        control_revocation = h.control_revocation + c.control,
        network_revocation = h.network_revocation + c.network
    FROM owner_changes AS c
    WHERE h.id = c.connection_id
    RETURNING h.id
  ), shares AS MATERIALIZED (
    SELECT s.connection_id
    FROM public.remote_shares AS s JOIN hosts AS h ON h.id = s.connection_id
    WHERE h.id IN (SELECT id FROM targets WHERE user_id IS NOT NULL)
    FOR SHARE OF s
  ), member_grants AS (
    UPDATE public.remote_member_grants AS g
    SET expires_at = p_deadline
    FROM targets AS t JOIN shares AS s ON s.connection_id = t.id
    WHERE g.connection_id = t.id AND g.user_id = t.user_id AND g.service = t.service
    RETURNING g.connection_id, g.user_id, g.service
  ), members AS (
    INSERT INTO public.remote_member_versions AS v (connection_id, user_id, control, network)
    SELECT connection_id, user_id,
      bool_or(service <> 'forward')::int, bool_or(service = 'forward')::int
    FROM member_grants
    GROUP BY connection_id, user_id
    ON CONFLICT (connection_id, user_id) DO UPDATE SET
      control = v.control + excluded.control,
      network = v.network + excluded.network
    RETURNING connection_id
  )
  SELECT coalesce(jsonb_agg(jsonb_build_object(
    'hostId', h.id, 'userId', h.user_id, 'connectionGeneration', h.connection_generation
  )), '[]'::jsonb)
  FROM hosts AS h
  WHERE h.status = 'online' AND h.revoked_at IS NULL
    AND h.id IN (SELECT id FROM owners UNION ALL SELECT connection_id FROM members);
$revoke$;
--> statement-breakpoint
-- Remove the void entry point after callers on the old API have drained
-- and no supported rollback target uses it.
CREATE OR REPLACE FUNCTION public.limit_computer_access(p_org_id text, p_deadline timestamp)
RETURNS void LANGUAGE sql VOLATILE STRICT AS $limit$
  SELECT public.revoke_capped_computer_access(p_org_id, p_deadline);
$limit$;
