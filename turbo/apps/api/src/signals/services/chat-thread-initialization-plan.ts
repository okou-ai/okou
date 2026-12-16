import {
  chatThreadMutation,
  type ChatThreadInsertValues,
} from "@okouai/db/operations/chat-thread-mutation";
import { count, exists, gte, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { nowDate } from "../../lib/time";
import { canonicalChatEventAppendCtes } from "./chat-event-append.service";
import { prepareChatEvent } from "./chat-event.service";
import type { createdChatThreadFromRow } from "./chat-thread-create.service";

function completedCreatedEventWrite() {
  return gte(
    new QueryBuilder()
      .select({ count: count() })
      .from(sql`created_thread_created_event`),
    0,
  );
}

/** Every child is gated by the winning INSERT, including both event sequences. */
export function chatThreadInitializationCtes(args: {
  readonly orgId: string;
  readonly values: ChatThreadInsertValues;
  readonly relation?: { readonly name: string; readonly statement: SQL };
  readonly eventId: string | undefined;
  readonly thread: ReturnType<typeof createdChatThreadFromRow>;
  readonly assistantMessage: string | undefined;
}) {
  const created = exists(
    new QueryBuilder()
      .select({})
      .from(sql`${sql.identifier("created_chat_thread")}`),
  );
  const ctes: SQL[] = [];
  ctes.push(
    chatThreadMutation({
      kind: "insert",
      name: "created_chat_thread",
      values: args.values,
      beforeEvents: args.relation,
      ignoreExisting: true,
      eventName: "created_thread_created_event",
      events: [
        {
          kind: "created",
          eventId: args.eventId,
          hidden: args.thread.hidden,
          createdAt: args.thread.createdAt,
        },
      ],
    }).sql,
  );
  if (args.assistantMessage !== undefined) {
    const seed = prepareChatEvent({
      chatThreadId: args.thread.id,
      userId: args.thread.userId,
      orgId: args.orgId,
      eventType: "output.message",
      content: args.assistantMessage,
      createdAt: nowDate(),
    });
    ctes.push(
      canonicalChatEventAppendCtes(
        [seed.row],
        "none",
        sql`${created} AND ${completedCreatedEventWrite()}`,
      ),
    );
  }
  return ctes;
}
