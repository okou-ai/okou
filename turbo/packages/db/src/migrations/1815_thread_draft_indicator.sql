ALTER TABLE "chat_thread_events" ADD COLUMN "has_draft" boolean;--> statement-breakpoint
ALTER TABLE "chat_threads" ADD COLUMN "has_draft" boolean DEFAULT false NOT NULL;--> statement-breakpoint
-- Existing clients and compacted snapshots advance through the same event stream
-- as new draft writes. Preserve sidebar order for clients unaware of hasDraft.
WITH changed AS (
  UPDATE chat_threads AS t SET has_draft = true
  FROM chat_thread_drafts AS d
  WHERE t.id = d.chat_thread_id AND t.user_id = d.user_id
    AND jsonb_array_length(d.draft_user_message->'parts') > 0
    AND NOT t.has_draft
  RETURNING t.id, t.user_id, t.org_id, t.last_message_at
), reserved AS (
  INSERT INTO chat_thread_event_sequences (user_id, org_id, last_seq_id)
  SELECT user_id, org_id, count(*) FROM changed
  GROUP BY user_id, org_id ORDER BY user_id, org_id
  ON CONFLICT (user_id, org_id) DO UPDATE
  SET last_seq_id = chat_thread_event_sequences.last_seq_id + excluded.last_seq_id
  RETURNING user_id, org_id, last_seq_id
)
INSERT INTO chat_thread_events
  (user_id, org_id, seq_id, chat_thread_id, kind, has_draft, created_at)
SELECT user_id, org_id,
  last_seq_id - row_number() OVER (PARTITION BY user_id, org_id ORDER BY id DESC) + 1,
  id, 'sort_touched', true, last_message_at
FROM changed JOIN reserved USING (user_id, org_id);
