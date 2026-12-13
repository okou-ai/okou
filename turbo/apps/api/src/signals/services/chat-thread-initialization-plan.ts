import { count, exists, gte, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { nowDate } from "../../lib/time";
import { canonicalChatEventAppendCtes } from "./chat-event-append.service";
import { prepareChatEvent } from "./chat-event.service";
import {
  chatThreadCreatedEventPlan,
  type createdChatThreadFromRow,
} from "./chat-thread-create.service";

function completedWrite(name: string) {
  return gte(
    new QueryBuilder()
      .select({ count: count() })
      .from(sql`${sql.identifier(name)}`),
    0,
  );
}

/** Every child is gated by the winning INSERT, including both event sequences. */
export function chatThreadInitializationCtes(args: {
  readonly orgId: string;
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
  const event = chatThreadCreatedEventPlan(
    { orgId: args.orgId, eventId: args.eventId, thread: args.thread },
    {
      gate: created,
      reservationSource: sql`${sql.identifier("created_thread_events_reserved")}`,
    },
  );
  ctes.push(
    sql`created_thread_events_reserved AS (${event.reservation})`,
    sql`created_thread_created_event AS (${event.insertion})`,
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
        sql`${created} AND ${completedWrite("created_thread_created_event")}`,
      ),
    );
  }
  return ctes;
}
