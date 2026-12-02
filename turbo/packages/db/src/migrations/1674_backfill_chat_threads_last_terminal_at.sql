-- okou:non-transactional
-- Stage 2 of #52982: Stage 1 (migration 1673 + last_terminal_at writes) shipped
-- in release #53042 (API promoted at 2026-12-02 14:30:15 UTC; outgoing 300s
-- drain ended at 2026-12-02 14:35:15 UTC).
-- Backfill the 7-day unread indicator lookback window (+1 day safety buffer = 8
-- days) for threads whose last_terminal_at is still NULL, in bounded PK batches.
-- Each batch commits independently and is idempotent on retry.
SET lock_timeout = '1s';
--> statement-breakpoint
SET statement_timeout = '10s';
--> statement-breakpoint
-- okou:batch-by-uuid
-- okou:explain-on-timeout
WITH batch AS MATERIALIZED (
  SELECT id, last_message_at, last_terminal_at
  FROM chat_threads
  WHERE ($1::uuid IS NULL OR id > $1::uuid)
  ORDER BY id
  LIMIT 1000
), targets AS MATERIALIZED (
  SELECT b.id
  FROM batch b
  WHERE b.last_message_at >= (now() AT TIME ZONE 'UTC') - interval '8 days'
    AND b.last_terminal_at IS NULL
), latest_terminal AS MATERIALIZED (
  SELECT t.id, latest.created_at
  FROM targets t
  CROSS JOIN LATERAL (
    SELECT e.created_at
    FROM chat_events e
    WHERE e.chat_thread_id = t.id
      AND e.event_type IN ('run.completed', 'run.failed', 'run.cancelled')
      AND e.created_at >= (now() AT TIME ZONE 'UTC') - interval '8 days'
    ORDER BY e.created_at DESC
    LIMIT 1
  ) latest
), updated AS (
  UPDATE chat_threads ct
  SET last_terminal_at = GREATEST(ct.last_terminal_at, lt.created_at)
  FROM latest_terminal lt
  WHERE ct.id = lt.id
    AND (ct.last_terminal_at IS NULL OR ct.last_terminal_at < lt.created_at)
  RETURNING ct.id
)
SELECT (SELECT id FROM batch ORDER BY id DESC LIMIT 1) AS next_cursor;
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
