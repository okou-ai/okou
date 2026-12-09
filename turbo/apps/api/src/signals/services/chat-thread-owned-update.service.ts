import { writeDb$ } from "../external/db";
import { command } from "ccstate";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, type SQL } from "drizzle-orm";

import { chatThreadEventInsertSql } from "./chat-thread-event.service";
import { chatThreadOrganizationCondition } from "./chat-thread-organization.service";

type ChatThreadEventFields = Omit<
  Parameters<typeof chatThreadEventInsertSql>[0],
  "userId" | "orgId" | "chatThreadId"
>;

/** A repeated owned UPDATE still appends the client's event so it can settle. */
export const updateOwnedChatThreadWithEvent$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly threadId: string;
      readonly set: Partial<typeof chatThreads.$inferInsert>;
      readonly where?: SQL;
      readonly event: ChatThreadEventFields;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const database = set(writeDb$);
    const [thread] = await database
      .update(chatThreads)
      .set(args.set)
      .where(
        and(
          eq(chatThreads.id, args.threadId),
          eq(chatThreads.userId, args.userId),
          chatThreadOrganizationCondition(args.orgId),
          args.where,
        ),
      )
      .returning({
        id: chatThreads.id,
        lastMessageAt: chatThreads.lastMessageAt,
      });
    signal.throwIfAborted();
    if (!thread) {
      return false;
    }
    await database.execute(
      chatThreadEventInsertSql({
        ...args.event,
        // Old readers understand sort_touched but ignore additive metadata payloads.
        // Preserve activity time so mute and workspace updates do not reorder threads.
        ...(args.event.muted === undefined &&
        args.event.kind !== "workspace_updated"
          ? {}
          : { createdAt: thread.lastMessageAt }),
        userId: args.userId,
        orgId: args.orgId,
        chatThreadId: thread.id,
      }),
    );
    signal.throwIfAborted();
    return true;
  },
);
