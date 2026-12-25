import { and, count, eq, gte, isNull, or, sql } from "drizzle-orm";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { projectAllowsUnread, unreadWindowStart } from "./chat-thread-unread";

/** Count every eligible thread in the indicator window across all workspaces. */
export function unreadIosNotificationThreadCondition(userId: string) {
  return and(
    eq(chatThreads.userId, userId),
    eq(chatThreads.hidden, false),
    eq(chatThreads.muted, false),
    eq(chatThreads.archived, false),
    gte(chatThreads.lastTerminalAt, unreadWindowStart()),
    projectAllowsUnread(),
    // Read cursors are published through JavaScript Dates, at millisecond precision.
    or(
      isNull(chatThreads.lastReadAt),
      gte(
        chatThreads.lastTerminalAt,
        sql`date_trunc('milliseconds', ${chatThreads.lastReadAt}) + interval '1 millisecond'`,
      ),
    ),
  );
}

/** Apply only the device-specific cutoff to the shared unread rows. */
export function iosBadgeCount(badgeClearedAt: Date | null) {
  if (badgeClearedAt === null) {
    return count();
  }
  const afterClear = gte(
    chatThreads.lastTerminalAt,
    new Date(badgeClearedAt.getTime() + 1),
  );
  return sql`${count()} filter (where ${afterClear})::int`.mapWith(
    pgIntegerDecoder,
  );
}
