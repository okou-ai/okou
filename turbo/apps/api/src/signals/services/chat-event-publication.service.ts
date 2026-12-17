import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, inArray } from "drizzle-orm";
import { db$ } from "../external/db";
import { command } from "ccstate";
import { logger } from "../../lib/log";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { waitUntil } from "../context/wait-until";
import { publishChatDatabaseSignal } from "../external/realtime";
import { isAbortError, onRejection, settle } from "../utils";
import { projectChatThreadSearch$ } from "./cron-project-chat-event-search.service";

const L = logger("chat:event-publication");

export interface ChatEventPublicationScope {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
}

/** Finite projection work. The producing entry owns its background lifetime. */
export const projectCommittedChatThreadSearch$ = command(
  async (
    { set },
    scope: ChatEventPublicationScope,
    signal: AbortSignal,
  ): Promise<void> => {
    await onRejection(set(projectChatThreadSearch$, scope, signal), (error) => {
      if (!isAbortError(error)) {
        L.error("Committed chat search publication failed", {
          threadId: scope.threadId,
          errorName: error instanceof Error ? error.name : "UnknownError",
          sqlState: safeSqlStateCode(error),
        });
        // Database errors can contain private message SQL parameters. Preserve
        // the failure for the entry's lifecycle without exposing that payload.
        throw new Error("Committed chat search publication failed");
      }
    });
  },
);

/** Realtime acknowledgement remains independent of search projection. */
export const publishChatThreadMessageCreated$ = command(
  async (
    _,
    args: ChatEventPublicationScope & { readonly syncThroughSeqId?: number },
    signal: AbortSignal,
  ): Promise<void> => {
    await publishChatDatabaseSignal(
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

/** Schedule background search projection and publish realtime notification. */
export const publishCommittedChatThreadEvents$ = command(
  async (
    { set },
    args: ChatEventPublicationScope & {
      readonly syncThroughSeqId?: number;
      readonly threadHidden?: boolean;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    waitUntil(
      set(
        projectCommittedChatThreadSearch$,
        { userId: args.userId, orgId: args.orgId, threadId: args.threadId },
        signal,
      ),
    );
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
