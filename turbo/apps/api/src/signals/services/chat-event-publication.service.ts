import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, inArray } from "drizzle-orm";
import { db$ } from "../external/db";
import { command } from "ccstate";
import { logger } from "../../lib/log";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { publishChatDatabaseSignal$ } from "../external/realtime";
import { settle } from "../utils";

const L = logger("chat:event-publication");

export interface ChatEventPublicationScope {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
}

/** Publish realtime notification for a committed chat thread message. */
export const publishChatThreadMessageCreated$ = command(
  async (
    { set },
    args: ChatEventPublicationScope & { readonly syncThroughSeqId?: number },
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      publishChatDatabaseSignal$,
      args,
      `chatThreadMessageCreated:${args.threadId}`,
      args.syncThroughSeqId === undefined
        ? null
        : { syncThroughSeqId: args.syncThroughSeqId },
    );
    signal.throwIfAborted();
  },
);

/** Resolve post-commit targets in one read when the producer lacks visibility. */
export const visibleChatBroadcastTargets$ = command(
  async (
    { get },
    orgId: string,
    targets: readonly Pick<ChatEventPublicationScope, "threadId" | "userId">[],
    signal: AbortSignal,
  ) => {
    if (!targets.length) {
      return [];
    }
    const result = await settle(
      get(db$)
        .select({ threadId: chatThreads.id, userId: chatThreads.userId })
        .from(chatThreads)
        .where(
          and(
            eq(chatThreads.orgId, orgId),
            inArray(
              chatThreads.id,
              targets.map((target) => {
                return target.threadId;
              }),
            ),
            eq(chatThreads.hidden, false),
          ),
        ),
      signal,
    );
    if (!result.ok) {
      // A failed notification lookup cannot undo committed output or billing.
      L.warn("Chat broadcast visibility unavailable", {
        sqlState: safeSqlStateCode(result.error),
      });
      return [];
    }
    const owners = new Map(
      result.value.map((row) => {
        return [row.threadId, row.userId];
      }),
    );
    return targets.filter((target) => {
      return owners.get(target.threadId) === target.userId;
    });
  },
);

/** Publish realtime notification for committed chat thread events. */
export const publishCommittedChatThreadEvents$ = command(
  async (
    { set },
    args: ChatEventPublicationScope & {
      readonly syncThroughSeqId?: number;
      readonly threadHidden?: boolean;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const visible =
      args.threadHidden === undefined
        ? (await set(visibleChatBroadcastTargets$, args.orgId, [args], signal))
            .length > 0
        : !args.threadHidden;
    if (visible) {
      await set(publishChatThreadMessageCreated$, args, signal);
    }
    signal.throwIfAborted();
  },
);
