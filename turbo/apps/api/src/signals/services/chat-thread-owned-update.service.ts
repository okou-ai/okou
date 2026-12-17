import { command } from "ccstate";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, type SQL, sql } from "drizzle-orm";

import { commitClientThreadUpdate$ } from "./chat-thread-metadata-write-plan";
import type { ThreadListEvent } from "@okouai/db/operations/chat-thread-mutation";
import { chatThreadOrganizationCondition } from "./chat-thread-organization.service";

export const updateOwnedChatThreadWithEvent$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly threadId: string;
      readonly set: Partial<
        Pick<
          typeof chatThreads.$inferInsert,
          | "pinnedAt"
          | "pinOrder"
          | "muted"
          | "archived"
          | "workspace"
          | "workspaceId"
          | "updatedAt"
        >
      >;
      readonly where?: SQL;
      readonly event: ThreadListEvent;
    },
    signal: AbortSignal,
  ) => {
    const event = args.event;
    return await set(
      commitClientThreadUpdate$,
      {
        ...args,
        where: sql`${and(eq(chatThreads.id, args.threadId), eq(chatThreads.userId, args.userId), chatThreadOrganizationCondition(args.orgId), args.where)}`,
        // Old readers treat metadata-only events as touches. Preserve recency.
        events: [
          event.muted !== undefined || event.kind === "workspace_updated"
            ? { ...event, createdAt: sql`t.last_message_at` }
            : event,
        ],
      },
      signal,
    );
  },
);
