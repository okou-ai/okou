import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { db$ } from "../external/db";

interface DeliveredNotificationReceipt {
  readonly identifier: string;
  readonly threadId: string;
  readonly runId: string;
}

export const reconcileDeliveredNotifications$ = command(
  async (
    { get },
    args: {
      readonly userId: string;
      readonly notifications: readonly DeliveredNotificationReceipt[];
    },
    signal: AbortSignal,
  ): Promise<string[]> => {
    const receipts = args.notifications;
    if (receipts.length === 0) {
      return [];
    }
    const threadIds = [
      ...new Set(
        receipts.map((receipt) => {
          return receipt.threadId;
        }),
      ),
    ];
    const runIds = [
      ...new Set(
        receipts.map((receipt) => {
          return receipt.runId;
        }),
      ),
    ];
    const db = get(db$);
    const [threads, terminals] = await Promise.all([
      db
        .select({
          id: chatThreads.id,
          lastReadAt: chatThreads.lastReadAt,
          hidden: chatThreads.hidden,
          muted: chatThreads.muted,
          archived: chatThreads.archived,
        })
        .from(chatThreads)
        .where(
          and(
            eq(chatThreads.userId, args.userId),
            inArray(chatThreads.id, threadIds),
          ),
        ),
      db
        .select({
          threadId: chatEvents.chatThreadId,
          runId: chatEvents.runId,
          createdAt: chatEvents.createdAt,
        })
        .from(chatEvents)
        .innerJoin(chatThreads, eq(chatThreads.id, chatEvents.chatThreadId))
        .where(
          and(
            eq(chatThreads.userId, args.userId),
            inArray(chatEvents.chatThreadId, threadIds),
            inArray(chatEvents.runId, runIds),
            chatEventTerminalPredicate(chatEvents.eventType),
          ),
        ),
    ]);
    signal.throwIfAborted();
    const owned = new Map(
      threads.map((thread) => {
        return [thread.id, thread];
      }),
    );
    const finished = new Map(
      terminals.map((terminal) => {
        return [`${terminal.threadId}:${terminal.runId}`, terminal.createdAt];
      }),
    );
    return receipts.flatMap((receipt) => {
      const thread = owned.get(receipt.threadId);
      if (!thread || thread.hidden || thread.muted || thread.archived) {
        return [receipt.identifier];
      }
      const terminalAt = finished.get(`${receipt.threadId}:${receipt.runId}`);
      // A missing terminal marker is not proof that a still-owned conversation was read.
      return terminalAt && thread.lastReadAt && terminalAt <= thread.lastReadAt
        ? [receipt.identifier]
        : [];
    });
  },
);
