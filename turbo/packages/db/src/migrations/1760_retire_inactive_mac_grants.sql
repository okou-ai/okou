-- Before independent checks, only five matching Mac allows granted access.
-- Reset dormant allows before deploying the new reader. Preserve denials and Nodes.
WITH inactive AS (
  SELECT g.connection_id
  FROM remote_service_grants g
  JOIN computer_use_hosts h ON h.id = g.connection_id
  WHERE coalesce(h.session_id, '') NOT LIKE 'gateway:_%'
    AND g.action = 'allow'
  GROUP BY g.connection_id
  HAVING count(*) <> 5 OR count(g.expires_at) NOT IN (0, 5)
    OR min(g.expires_at) <> max(g.expires_at)
)
UPDATE remote_service_grants g SET action = 'ask', expires_at = NULL
FROM inactive WHERE g.connection_id = inactive.connection_id AND g.action = 'allow';
--> statement-breakpoint
-- Mac tickets already ignored the pre-service blanket flag.
UPDATE computer_use_hosts SET access_allowed = false, access_expires_at = NULL
WHERE access_allowed AND coalesce(session_id, '') NOT LIKE 'gateway:_%';
