import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { projects } from "@okouai/db/schema/project";
import { and, eq, gt, isNull, or } from "drizzle-orm";
import { now } from "../../lib/time";

const UNREAD_LOOKBACK_MS = 7 * 24 * 60 * 60 * 1000;

/** Inclusive start of the rolling window shared by indicators and iOS badges. */
export function unreadWindowStart(): Date {
  return new Date(now() - UNREAD_LOOKBACK_MS);
}

export function threadProjectJoin() {
  return and(
    eq(projects.id, chatThreads.projectId),
    eq(projects.userId, chatThreads.userId),
    eq(projects.orgId, chatThreads.orgId),
  );
}

/** Restoring a Project must not bring back replies from before its last archive. */
export function projectAllowsUnread() {
  return or(
    isNull(chatThreads.projectId),
    and(
      eq(projects.archived, false),
      or(
        isNull(projects.lastArchivedAt),
        gt(chatThreads.lastTerminalAt, projects.lastArchivedAt),
      ),
    ),
  );
}
