import {
  and,
  count,
  eq,
  gte,
  isNull,
  sql,
  type SQL,
  type SQLWrapper,
} from "drizzle-orm";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { projectAllowsUnread, unreadWindowStart } from "./chat-thread-unread";

// Both read and badge cursors are acknowledged at millisecond precision.
function afterCursor(cursor: SQLWrapper): SQL {
  const later = gte(
    chatThreads.lastTerminalAt,
    sql`date_trunc('milliseconds', ${cursor}) + interval '1 millisecond'`,
  );
  return sql`(${isNull(cursor)} or ${later})`;
}

/** Count every eligible thread in the indicator window across all workspaces. */
export function unreadIosNotificationThreadCondition(userId: string) {
  return and(
    eq(chatThreads.userId, userId),
    eq(chatThreads.hidden, false),
    eq(chatThreads.muted, false),
    eq(chatThreads.archived, false),
    gte(chatThreads.lastTerminalAt, unreadWindowStart()),
    projectAllowsUnread(),
    afterCursor(chatThreads.lastReadAt),
  );
}

/** Apply only the device-specific cutoff to the shared unread rows. */
export function iosBadgeCount(badgeClearedAt: Date | SQL) {
  const afterClear =
    badgeClearedAt instanceof Date
      ? gte(chatThreads.lastTerminalAt, new Date(badgeClearedAt.getTime() + 1))
      : afterCursor(badgeClearedAt);
  return sql`${count()} filter (where ${afterClear})::int`.mapWith(
    pgIntegerDecoder,
  );
}
