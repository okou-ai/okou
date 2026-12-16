-- The caller holds the organization policy row for update. VOLATILE gives
-- these writes a fresh snapshot after waiting for in-flight grant writers.
CREATE OR REPLACE FUNCTION public.limit_computer_access(p_org_id text, p_deadline timestamp)
RETURNS void LANGUAGE sql VOLATILE STRICT AS $limit$
  UPDATE public.computer_use_hosts
  SET access_expires_at = p_deadline
  WHERE org_id = p_org_id AND access_allowed
    AND (access_expires_at IS NULL OR access_expires_at > p_deadline);

  UPDATE public.remote_service_grants AS g
  SET expires_at = p_deadline
  FROM public.computer_use_hosts AS h
  WHERE h.org_id = p_org_id AND h.id = g.connection_id
    AND g.action = 'allow' AND (g.expires_at IS NULL OR g.expires_at > p_deadline);

  UPDATE public.remote_member_grants AS g
  SET expires_at = p_deadline
  FROM public.computer_use_hosts AS h
  WHERE h.org_id = p_org_id AND h.id = g.connection_id
    AND g.action = 'allow' AND (g.expires_at IS NULL OR g.expires_at > p_deadline);
$limit$;
