-- okou:non-transactional
-- Chat search reads only visible threads, and the API no longer publishes
-- search documents for hidden ones. Remove the documents already published
-- for hidden threads so the search GIN index stops carrying postings that no
-- search can return. Watermarks stay: they still gate chat_events retention.
SET lock_timeout = '1s';
--> statement-breakpoint
-- Each procedure iteration commits the documents of one bounded range of
-- hidden thread IDs.
SET statement_timeout = '30min';
--> statement-breakpoint
CREATE OR REPLACE PROCEDURE "delete_hidden_chat_search_messages"()
LANGUAGE plpgsql
AS $$
DECLARE
  last_id uuid;
  next_id uuid;
BEGIN
  LOOP
    SELECT "batch"."id" INTO next_id
    FROM (
      SELECT "id" FROM "chat_threads"
      WHERE "hidden" AND (last_id IS NULL OR "id" > last_id)
      ORDER BY "id"
      LIMIT 100
    ) AS "batch"
    ORDER BY "batch"."id" DESC
    LIMIT 1;
    EXIT WHEN next_id IS NULL;

    DELETE FROM "chat_event_search_messages" AS "message"
    USING "chat_threads" AS "thread"
    WHERE "thread"."id" = "message"."chat_thread_id"
      AND "thread"."hidden"
      AND (last_id IS NULL OR "thread"."id" > last_id)
      AND "thread"."id" <= next_id;

    COMMIT;
    last_id := next_id;
  END LOOP;
END;
$$;
--> statement-breakpoint
CALL "delete_hidden_chat_search_messages"();
--> statement-breakpoint
DROP PROCEDURE "delete_hidden_chat_search_messages"();
--> statement-breakpoint
RESET statement_timeout;
--> statement-breakpoint
RESET lock_timeout;
