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
    const rows = await get(db$)
      .select({
        id: chatThreads.id,
        lastReadAt: chatThreads.lastReadAt,
        hidden: chatThreads.hidden,
        muted: chatThreads.muted,
        archived: chatThreads.archived,
        runId: chatEvents.runId,
        terminalAt: chatEvents.createdAt,
      })
      .from(chatThreads)
      .leftJoin(
        chatEvents,
        and(
          eq(chatEvents.chatThreadId, chatThreads.id),
          inArray(chatEvents.runId, runIds),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .where(
        and(
          eq(chatThreads.userId, args.userId),
          inArray(chatThreads.id, threadIds),
        ),
      );
    signal.throwIfAborted();
    const owned = new Map<
      string,
      Pick<
        (typeof rows)[number],
        "lastReadAt" | "hidden" | "muted" | "archived"
      >
    >();
    const finished = new Map<string, Date>();
    for (const row of rows) {
      owned.set(row.id, row);
      if (row.runId !== null && row.terminalAt !== null) {
        finished.set(`${row.id}:${row.runId}`, row.terminalAt);
      }
    }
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
