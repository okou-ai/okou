import { sql } from "drizzle-orm";
import { PgDialect } from "drizzle-orm/pg-core";
import type postgres from "postgres";
import { chatThreadMutation } from "../../src/operations/chat-thread-mutation";

// Migration 1815 must publish into existing user/org streams so compacted
// snapshots also pick up the indicator without changing conversation order.
export async function backfillThreadDraftIndicators(
  transaction: postgres.TransactionSql,
) {
  const mutation = chatThreadMutation({
    kind: "update",
    name: "draft_indicator",
    set: { hasDraft: true },
    from: sql`chat_thread_drafts AS d`,
    where: sql`chat_threads.id = d.chat_thread_id
      AND chat_threads.user_id = d.user_id
      AND jsonb_array_length(d.draft_user_message->'parts') > 0
      AND NOT chat_threads.has_draft`,
    events: [
      {
        kind: "sort_touched",
        hasDraft: true,
        createdAt: sql`t.last_message_at`,
      },
    ],
  });
  const query = new PgDialect().sqlToQuery(
    sql`WITH ${mutation.sql} SELECT count(*) FROM thread_published`.inlineParams(),
  );
  await transaction.unsafe(query.sql);
}
