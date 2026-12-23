import {
  chatEventManualInputPredicate,
  chatEvents,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, desc, eq, gte, type SQLWrapper } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { db$ } from "../external/db";

/**
 * Platform schedules run at the platform's expense, so an occurrence is served
 * only when its owner sent a manual input in the same workspace within this
 * window.
 */
const PLATFORM_SCHEDULE_ACTIVITY_WINDOW_MS = 7 * 24 * 60 * 60_000;

interface ActivityOwner {
  readonly orgId: string | SQLWrapper;
  readonly userId: string | SQLWrapper;
}

function platformOwnerActivityCondition(owner: ActivityOwner, since: Date) {
  return and(
    eq(chatEvents.orgId, owner.orgId),
    eq(chatEvents.userId, owner.userId),
    gte(chatEvents.createdAt, since),
    chatEventManualInputPredicate(
      chatEvents.eventType,
      chatEvents.contextType,
      chatEvents.userId,
      chatEvents.orgId,
    ),
  );
}

export function activityWindowStart(at: Date) {
  return new Date(at.getTime() - PLATFORM_SCHEDULE_ACTIVITY_WINDOW_MS);
}

export function activePlatformScheduleOwnerQuery(
  owner: ActivityOwner,
  at: Date,
) {
  return new QueryBuilder()
    .select({ createdAt: chatEvents.createdAt })
    .from(chatEvents)
    .where(platformOwnerActivityCondition(owner, activityWindowStart(at)))
    .orderBy(desc(chatEvents.createdAt))
    .limit(1);
}

export const platformScheduleOwnerIsActive$ = command(
  async (
    { get },
    owner: { readonly orgId: string; readonly userId: string },
    at: Date,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const activity = activePlatformScheduleOwnerQuery(owner, at).as("activity");
    const [manualInput] = await get(db$).select().from(activity);
    signal.throwIfAborted();
    return manualInput !== undefined;
  },
);
