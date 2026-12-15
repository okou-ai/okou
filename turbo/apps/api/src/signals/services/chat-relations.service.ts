import type { RelatedChat } from "@okouai/api-contracts/contracts/chat-relations";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatRelations } from "@okouai/db/schema/chat-relation";
import { queuedChatThreads } from "@okouai/db/schema/queued-chat-thread";
import { command } from "ccstate";
import { and, desc, eq, max, or, sql, sum } from "drizzle-orm";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { db$ } from "../external/db";

interface RelationOwner {
  readonly orgId: string;
  readonly userId: string;
}
interface RelationQuery extends RelationOwner {
  readonly threadId: string;
}
function ownedRelations(owner: RelationOwner) {
  return and(
    eq(chatRelations.orgId, owner.orgId),
    eq(chatRelations.userId, owner.userId),
  );
}
function relatedChatStatus(
  threadId: string | null,
  runStatus: string | null,
  queuedThreadId: string | null,
): RelatedChat["status"] {
  if (threadId === null) {
    return "unavailable";
  }
  return runStatus === "running"
    ? "running"
    : runStatus === "pending" || queuedThreadId !== null
      ? "queued"
      : "idle";
}
export const createdChatRelations$ = command(
  async ({ get }, query: RelationQuery, signal: AbortSignal) => {
    const rows = await get(db$)
      .select({
        relation: chatRelations,
        matchedThreadId: chatThreads.id,
        title: chatThreads.title,
        runStatus: activeAgentRuns.status,
        queuedThreadId: queuedChatThreads.chatThreadId,
      })
      .from(chatRelations)
      .leftJoin(
        chatThreads,
        and(
          eq(chatThreads.id, chatRelations.targetChatThreadId),
          eq(chatThreads.userId, query.userId),
          eq(chatThreads.orgId, query.orgId),
        ),
      )
      .leftJoin(
        activeAgentRuns,
        and(
          eq(activeAgentRuns.chatThreadId, chatThreads.id),
          eq(activeAgentRuns.orgId, query.orgId),
          eq(activeAgentRuns.userId, query.userId),
        ),
      )
      .leftJoin(
        queuedChatThreads,
        eq(queuedChatThreads.chatThreadId, chatThreads.id),
      )
      .where(
        and(
          ownedRelations(query),
          eq(chatRelations.type, "created"),
          eq(chatRelations.sourceChatThreadId, query.threadId),
        ),
      )
      .orderBy(desc(chatRelations.createdAt), desc(chatRelations.id));
    signal.throwIfAborted();
    return {
      items: rows.map((row) => {
        return {
          threadId: row.relation.targetChatThreadId,
          title: row.matchedThreadId !== null ? row.title : null,
          status: relatedChatStatus(
            row.matchedThreadId,
            row.runStatus,
            row.queuedThreadId,
          ),
          id: row.relation.id,
          sourceRunId: row.relation.sourceRunId,
          createdAt: row.relation.createdAt.toISOString(),
        };
      }),
    };
  },
);
export const chatCommunications$ = command(
  async ({ get }, query: RelationQuery, signal: AbortSignal) => {
    const db = get(db$);
    // Each direction uses its owner/thread index; aggregate only this chat's message facts.
    const outgoing = db
      .select({
        peerId: chatRelations.targetChatThreadId,
        createdAt: chatRelations.createdAt,
        sent: sql`1::integer`.mapWith(pgIntegerDecoder).as("sent"),
        received: sql`0::integer`.mapWith(pgIntegerDecoder).as("received"),
      })
      .from(chatRelations)
      .where(
        and(
          ownedRelations(query),
          eq(chatRelations.type, "message"),
          eq(chatRelations.sourceChatThreadId, query.threadId),
        ),
      );
    const incoming = db
      .select({
        peerId: chatRelations.sourceChatThreadId,
        createdAt: chatRelations.createdAt,
        sent: sql`0::integer`.mapWith(pgIntegerDecoder).as("sent"),
        received: sql`1::integer`.mapWith(pgIntegerDecoder).as("received"),
      })
      .from(chatRelations)
      .where(
        and(
          ownedRelations(query),
          eq(chatRelations.type, "message"),
          eq(chatRelations.targetChatThreadId, query.threadId),
        ),
      );
    const messages = outgoing.unionAll(incoming).as("messages");
    const peers = db
      .select({
        peerId: messages.peerId,
        createdAt: sql`${max(messages.createdAt)}::timestamp`
          .mapWith(chatRelations.createdAt)
          .as("peer_last_message_at"),
        sentCount: sql`${sum(messages.sent)}::integer`
          .mapWith(pgIntegerDecoder)
          .as("sent_count"),
        receivedCount: sql`${sum(messages.received)}::integer`
          .mapWith(pgIntegerDecoder)
          .as("received_count"),
      })
      .from(messages)
      .groupBy(messages.peerId)
      .as("peers");
    const rows = await db
      .select({
        peerId: peers.peerId,
        createdAt: peers.createdAt,
        sentCount: peers.sentCount,
        receivedCount: peers.receivedCount,
        matchedThreadId: chatThreads.id,
        title: chatThreads.title,
        runStatus: activeAgentRuns.status,
        queuedThreadId: queuedChatThreads.chatThreadId,
      })
      .from(peers)
      .leftJoin(
        chatThreads,
        and(
          eq(chatThreads.id, peers.peerId),
          eq(chatThreads.userId, query.userId),
          eq(chatThreads.orgId, query.orgId),
        ),
      )
      .leftJoin(
        activeAgentRuns,
        and(
          eq(activeAgentRuns.chatThreadId, chatThreads.id),
          eq(activeAgentRuns.orgId, query.orgId),
          eq(activeAgentRuns.userId, query.userId),
        ),
      )
      .leftJoin(
        queuedChatThreads,
        eq(queuedChatThreads.chatThreadId, chatThreads.id),
      )
      .orderBy(desc(peers.createdAt), desc(peers.peerId));
    signal.throwIfAborted();
    return {
      items: rows.map((row) => {
        return {
          threadId: row.peerId,
          title: row.matchedThreadId !== null ? row.title : null,
          status: relatedChatStatus(
            row.matchedThreadId,
            row.runStatus,
            row.queuedThreadId,
          ),
          sentCount: row.sentCount,
          receivedCount: row.receivedCount,
          lastMessageAt: row.createdAt.toISOString(),
        };
      }),
    };
  },
);
export const chatRelationMessages$ = command(
  async (
    { get },
    query: RelationQuery,
    peerId: string,
    signal: AbortSignal,
  ) => {
    const rows = await get(db$)
      .select({ relation: chatRelations, payload: chatEvents.payload })
      .from(chatRelations)
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.id, chatRelations.messageEventId),
          eq(chatEvents.chatThreadId, chatRelations.targetChatThreadId),
        ),
      )
      .where(
        and(
          ownedRelations(query),
          eq(chatRelations.type, "message"),
          or(
            and(
              eq(chatRelations.sourceChatThreadId, query.threadId),
              eq(chatRelations.targetChatThreadId, peerId),
            ),
            and(
              eq(chatRelations.targetChatThreadId, query.threadId),
              eq(chatRelations.sourceChatThreadId, peerId),
            ),
          ),
        ),
      )
      .orderBy(desc(chatRelations.createdAt), desc(chatRelations.id));
    signal.throwIfAborted();
    return {
      items: rows.map(({ relation, payload }) => {
        if (relation.messageEventId === null) {
          throw new Error("Message relation is missing its accepted event");
        }
        return {
          id: relation.id,
          direction:
            relation.sourceChatThreadId === query.threadId
              ? ("sent" as const)
              : ("received" as const),
          sourceChatThreadId: relation.sourceChatThreadId,
          targetChatThreadId: relation.targetChatThreadId,
          sourceRunId: relation.sourceRunId,
          targetRunId: relation.targetRunId,
          messageEventId: relation.messageEventId,
          createdAt: relation.createdAt.toISOString(),
          userMessage: payload?.userMessage ?? null,
        };
      }),
    };
  },
);
